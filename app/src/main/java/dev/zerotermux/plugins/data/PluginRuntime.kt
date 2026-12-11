package dev.zerotermux.plugins.data

import android.content.Context
import android.util.Log
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.OsReleaseInfo
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.data.environmentFilesPresent
import dev.zerotermux.environment.data.environmentLaunchSpec
import dev.zerotermux.environment.data.environmentRootfsDir
import dev.zerotermux.environment.data.pluginScriptSessionAllowed
import dev.zerotermux.environment.data.uiLocaleTag
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.PanelContribution
import dev.zerotermux.plugins.PanelSchema
import dev.zerotermux.plugins.PluginCallResult
import dev.zerotermux.plugins.PluginEnvironmentInfo
import dev.zerotermux.plugins.PluginKind
import dev.zerotermux.plugins.PluginPanelData
import dev.zerotermux.plugins.PluginPanelResult
import dev.zerotermux.plugins.ServiceContribution
import dev.zerotermux.plugins.PluginRequest
import dev.zerotermux.plugins.PluginResponse
import dev.zerotermux.plugins.PluginScriptEvent
import dev.zerotermux.plugins.PluginScriptResult
import dev.zerotermux.plugins.SCRIPT_HOST_RUNTIMES
import dev.zerotermux.plugins.ScriptFailure
import dev.zerotermux.plugins.ScriptFailureKind
import dev.zerotermux.plugins.panelItems
import dev.zerotermux.plugins.panelSchemaWithOptions
import dev.zerotermux.plugins.scriptRunsAsRoot
import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.runtime.data.findSuPath
import dev.zerotermux.runtime.data.runtimePaths
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import dev.zerotermux.plugins.failureId

/**
 * Runs plugin scripts inside environments (doc/plugins.md, Script protocol). A call builds
 * the same launch a terminal session would get, swaps the program for `sh <script>` through
 * [PluginScriptLaunch], writes the protocol request to the script's standard input and reads
 * the answer through [PluginScriptRunner].
 */
internal class PluginRuntime(context: Context) : PluginServiceBackend {
    private val appContext = context.applicationContext
    private val paths = runtimePaths(appContext)
    private val pluginsRoot = File(appContext.filesDir, PluginDirs.ROOT)
    private val dataRoot = File(appContext.filesDir, PluginDirs.DATA)

    /** Whether [environment] can host plugin scripts: real files on a runtime with a script launch. */
    override fun supportsScripts(environment: LinuxEnvironment): Boolean =
        environment.runtime in SCRIPT_HOST_RUNTIMES &&
            environmentFilesPresent(appContext.filesDir, environment)

    /**
     * One script call. [kind] picks the default timeout unless [timeoutMs] overrides it —
     * the `runtime.*` and `task.run` kinds have no default because their callers decide.
     * [values] is the request payload (form values, the selected panel item). Event lines
     * the script prints reach [onEvent] while it runs. The plugin must be enabled and
     * apply to [environment] — the callers filter contributions, this does not check again.
     */
    suspend fun call(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        kind: PluginKind,
        script: String,
        values: Map<String, Any?> = emptyMap(),
        timeoutMs: Long? = null,
        onEvent: (PluginScriptEvent) -> Unit = {},
    ): PluginCallResult {
        val request = pluginRequest(environment, profile, kind, values)
        // Building the spec touches the filesystem (rootfs checks, resolv.conf, the data
        // directory), so it runs on the IO dispatcher like the process spawn itself. The
        // request's ZT_* variables ride the same spec as environment pairs.
        val spec = try {
            withContext(Dispatchers.IO) {
                scriptSpec(
                    plugin, environment, profile, script,
                    PluginScriptProtocol.environmentVariables(request),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            // Launch errors are internal; the interface words the failure itself.
            return PluginCallResult.Failed(kind = null, message = null)
        } catch (e: RuntimeException) {
            return PluginCallResult.Failed(kind = null, message = null)
        } ?: return PluginCallResult.Unsupported
        return try {
            val timeout = timeoutMs
                ?: PluginScriptProtocol.defaultTimeoutMs(kind)
                ?: error("plugin call $kind has no timeout")
            when (
                val result = PluginScriptRunner.run(
                    spec, PluginScriptProtocol.encodeRequest(request), timeout, onEvent = onEvent,
                )
            ) {
                is PluginScriptResult.Responded -> PluginCallResult.Responded(result.response)
                is PluginScriptResult.Failed -> {
                    logScriptFailure(plugin, kind, result.failure)
                    // The interface words failures itself per ScriptFailureKind; the
                    // message carries only the script's declared error, never raw
                    // engine stderr — that stays in the log.
                    PluginCallResult.Failed(
                        result.failure.kind,
                        result.failure.response?.error?.takeIf { it.isNotBlank() },
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            PluginCallResult.Failed(kind = null, message = null)
        } catch (e: RuntimeException) {
            PluginCallResult.Failed(kind = null, message = null)
        }
    }

    /** Loads a panel: parses its schema file, then runs panel.load for the values and items. */
    suspend fun loadPanel(
        plugin: InstalledPlugin,
        panel: PanelContribution,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        onEvent: (PluginScriptEvent) -> Unit = {},
    ): PluginPanelResult {
        val schema = readSchema(plugin, panel) ?: return PluginPanelResult.Failed(null, "panel_schema")
        return when (
            val result = call(
                plugin, environment, profile, PluginKind.PanelLoad, panel.script,
                onEvent = onEvent,
            )
        ) {
            PluginCallResult.Unsupported -> PluginPanelResult.Unsupported
            is PluginCallResult.Failed -> PluginPanelResult.Failed(result.message, result.kind.failureId)
            is PluginCallResult.Responded -> {
                val response = result.response
                if (!response.ok) {
                    PluginPanelResult.Failed(response.error, failure = null)
                } else {
                    // The response's `options` replace choice fields' static options; a
                    // choice field left with none fails the load.
                    val merged = panelSchemaWithOptions(schema, response.options)
                        ?: return PluginPanelResult.Failed(null, "panel_options")
                    PluginPanelResult.Ready(
                        PluginPanelData(
                            schema = merged,
                            values = response.values ?: emptyMap(),
                            items = panelItems(response.items),
                        ),
                    )
                }
            }
        }
    }

    /** Writes the failure's diagnostics — kind, exit status, stderr tail — to logcat. */
    private fun logScriptFailure(plugin: InstalledPlugin, kind: PluginKind, failure: ScriptFailure) {
        val head = "plugin=${plugin.id} kind=${kind.wireName} failure=${failure.kind}" +
            (failure.exitCode?.let { " exit=$it" } ?: "") +
            (failure.detail?.let { " detail=$it" } ?: "")
        val stderr = failure.stderrTail.takeLast(LOGGED_STDERR_CHARS)
        Log.w(TAG, if (stderr.isBlank()) head else "$head\nstderr (tail):\n$stderr")
    }

    private suspend fun readSchema(plugin: InstalledPlugin, panel: PanelContribution): PanelSchema? =
        withContext(Dispatchers.IO) {
            val versionDir = File(pluginsRoot, plugin.id).resolve(plugin.manifest.version)
            val file = File(versionDir, panel.schema)
            if (!file.toPath().normalize().startsWith(versionDir.toPath())) return@withContext null
            runCatching { file.takeIf { it.isFile }?.readText() }.getOrNull()
                ?.let(PluginDataFiles::parsePanelSchema)
        }

    /**
     * The session launch for [environment] with the plugin's files bound in and `sh <script>`
     * as the program. Null when the environment cannot host scripts. [extraEnv] are extra
     * guest `KEY=VALUE` pairs (the protocol-2 `ZT_*` variables); [requestFile] names a file
     * inside the data directory exposed to the guest as `ZT_REQUEST` for session runs.
     */
    suspend fun scriptSpec(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        script: String,
        extraEnv: Map<String, String> = emptyMap(),
        requestFile: String? = null,
    ): LaunchSpec? {
        if (!supportsScripts(environment)) return null
        val files = PluginScriptLaunch.PluginFiles(
            id = plugin.id,
            dir = File(pluginsRoot, plugin.id).resolve(plugin.manifest.version).path,
            // The data directory is created on first use so the read-write bind always has a target.
            dataDir = File(dataRoot, plugin.id).apply { mkdirs() }.path,
        )
        if (!File(files.dir).isDirectory) return null
        // su is re-resolved per call, not taken from the cached paths: KernelSU's su
        // appears only for authorized uids and that answer can change while the app runs.
        val suPaths = paths.copy(suPath = findSuPath())
        // chroot's launch is a su stdin script, not a spec the proot/chroot-ng
        // rewriters can patch, so its script spec is built directly. It is also
        // the single entry every plugin session launch passes through, so the
        // chroot host check lives here: ruri mounts are torn down only by the
        // environment's own lifecycle, and a script session on an environment
        // that cannot own them would leak them with no one left to remove them.
        if (environment.runtime == RuntimeKind.Chroot) {
            val envDir = environmentRootfsDir(appContext.filesDir, environment).parentFile
                ?: return null
            if (!pluginScriptSessionAllowed(
                    envDir, environment, viaSessionRecord = requestFile != null,
                )
            ) {
                return null
            }
            return PluginScriptLaunch.rootfsChroot(
                suPaths, appContext.filesDir, environment, profile, files, script,
                extraEnv, requestFile,
            )
        }
        val base = withContext(Dispatchers.IO) {
            environmentLaunchSpec(appContext.filesDir, suPaths, environment, profile)
        } ?: return null
        return when (environment.runtime) {
            RuntimeKind.Termux -> PluginScriptLaunch.termuxProot(base, files, script, extraEnv, requestFile)
            RuntimeKind.PRoot, RuntimeKind.Plugin ->
                PluginScriptLaunch.rootfsProot(base, files, script, extraEnv, requestFile)
            RuntimeKind.ChrootNg ->
                PluginScriptLaunch.rootfsChrootNg(base, files, script, extraEnv, requestFile)
            else -> null
        }
    }

    /**
     * The protocol request for one call: the UI locale, the environment's os-release
     * identity and whether its scripts run as uid 0. An environment whose os-release is
     * not on record yet reports [OsReleaseInfo.EMPTY] — plugins match it like any other.
     */
    internal fun pluginRequest(
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        kind: PluginKind,
        values: Map<String, Any?>,
    ): PluginRequest = PluginRequest(
        kind = kind,
        locale = uiLocaleTag(appContext),
        environment = PluginEnvironmentInfo(
            id = environment.id,
            os = environment.osRelease ?: OsReleaseInfo.EMPTY,
            runtime = environment.runtime,
            root = scriptRunsAsRoot(environment.runtime, profile),
        ),
        values = values,
    )

    /**
     * The `runtime.start` call: the script answers, then keeps running as the runtime's
     * supervisor. [PluginRuntimeCall.Ready] carries the live process the caller must close
     * when the runtime stops; a script that exits right after answering still counts as
     * ready — its exit watcher flips the environment back to stopped. Event lines reach
     * [onEvent] for the process's whole life.
     */
    suspend fun callPersistent(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        kind: PluginKind,
        script: String,
        responseTimeoutMs: Long,
        profile: RuntimeProfile? = null,
        onEvent: (PluginScriptEvent) -> Unit = {},
    ): PluginRuntimeCall {
        val request = pluginRequest(environment, profile, kind, emptyMap())
        val spec = try {
            withContext(Dispatchers.IO) {
                scriptSpec(
                    plugin, environment, profile, script,
                    PluginScriptProtocol.environmentVariables(request),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            return PluginRuntimeCall.Failed(kind = null, message = null)
        } catch (e: RuntimeException) {
            return PluginRuntimeCall.Failed(kind = null, message = null)
        } ?: return PluginRuntimeCall.Unsupported
        return try {
            when (
                val result = PluginScriptRunner.runPersistent(
                    spec, PluginScriptProtocol.encodeRequest(request), responseTimeoutMs,
                    onEvent = onEvent,
                )
            ) {
                is PluginScriptRunner.PersistentScriptResult.Ready -> {
                    PluginOpens.emit(result.response.open)
                    PluginRuntimeCall.Ready(result.response, result.call)
                }
                is PluginScriptRunner.PersistentScriptResult.Failed -> {
                    logScriptFailure(plugin, kind, result.failure)
                    PluginRuntimeCall.Failed(
                        result.failure.kind,
                        result.failure.response?.error?.takeIf { it.isNotBlank() }
                            ?: result.failure.response?.message?.takeIf { it.isNotBlank() },
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            PluginRuntimeCall.Failed(kind = null, message = null)
        } catch (e: RuntimeException) {
            PluginRuntimeCall.Failed(kind = null, message = null)
        }
    }

    /**
     * The JSON-Lines variant of [callPersistent] for `service.start`: the script answers
     * once, then keeps running as the service's supervisor and reports `status`/`open`/
     * `progress` event lines until it exits.
     */
    override suspend fun startService(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        service: ServiceContribution,
        onEvent: (PluginScriptEvent) -> Unit,
    ): PluginRuntimeCall = callPersistent(
        plugin, environment, PluginKind.ServiceStart, service.script,
        responseTimeoutMs = SERVICE_START_RESPONSE_TIMEOUT_MS,
        profile = profile,
        onEvent = onEvent,
    )

    /**
     * `service.stop` for [PluginServiceManager]: a bounded one-shot call; the caller kills
     * the process tree right after regardless of the answer.
     */
    override suspend fun stopService(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        service: ServiceContribution,
    ) {
        call(
            plugin, environment, profile, PluginKind.ServiceStop, service.script,
            timeoutMs = SERVICE_STOP_TIMEOUT_MS,
        )
    }

    private companion object {
        const val TAG = "PluginRuntime"
        const val LOGGED_STDERR_CHARS = 3_000
    }
}

/** The outcome of [PluginRuntime.callPersistent]. */
internal sealed interface PluginRuntimeCall {
    /** The script answered and stays alive; close [call] to end the runtime. */
    data class Ready(
        val response: PluginResponse,
        val call: PluginScriptRunner.PersistentScriptCall,
    ) : PluginRuntimeCall

    data class Failed(val kind: ScriptFailureKind?, val message: String?) : PluginRuntimeCall

    /** The environment cannot host the script right now (files gone, runtime unsupported). */
    data object Unsupported : PluginRuntimeCall
}
