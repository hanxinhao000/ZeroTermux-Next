package dev.zerotermux.plugins.data

import android.content.Context
import android.util.Log
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.data.environmentFilesPresent
import dev.zerotermux.environment.data.environmentLaunchSpec
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.PanelContribution
import dev.zerotermux.plugins.PanelSchema
import dev.zerotermux.plugins.PluginCallResult
import dev.zerotermux.plugins.PluginEnvironmentInfo
import dev.zerotermux.plugins.PluginKind
import dev.zerotermux.plugins.PluginPanelData
import dev.zerotermux.plugins.PluginPanelResult
import dev.zerotermux.plugins.PluginResponse
import dev.zerotermux.plugins.ScriptFailureKind
import dev.zerotermux.plugins.ServiceContribution
import dev.zerotermux.plugins.panelItems
import dev.zerotermux.plugins.PluginRequest
import dev.zerotermux.plugins.PluginScriptResult
import dev.zerotermux.plugins.SCRIPT_HOST_RUNTIMES
import dev.zerotermux.plugins.ScriptFailure
import dev.zerotermux.plugins.pluginEnvironment
import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.runtime.data.runtimePaths
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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
     * [values] is the request payload (form values, the selected panel item). The plugin
     * must be enabled and apply to [environment] — the callers filter contributions,
     * this does not check again.
     */
    suspend fun call(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        kind: PluginKind,
        script: String,
        values: Map<String, Any?> = emptyMap(),
        timeoutMs: Long? = null,
    ): PluginCallResult {
        // Building the spec touches the filesystem (rootfs checks, resolv.conf, the data
        // directory), so it runs on the IO dispatcher like the process spawn itself.
        val spec = try {
            withContext(Dispatchers.IO) { scriptSpec(plugin, environment, profile, script) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            // Launch errors are internal; the interface words the failure itself.
            return PluginCallResult.Failed(kind = null, message = null)
        } catch (e: RuntimeException) {
            return PluginCallResult.Failed(kind = null, message = null)
        } ?: return PluginCallResult.Unsupported
        return try {
            val request = PluginRequest(
                kind = kind,
                environment = PluginEnvironmentInfo(environment.id, environment.distribution.pluginEnvironment),
                values = values,
            )
            val timeout = timeoutMs
                ?: PluginScriptProtocol.defaultTimeoutMs(kind)
                ?: error("plugin call $kind has no timeout")
            when (val result = PluginScriptRunner.run(spec, request, timeout)) {
                is PluginScriptResult.Responded -> {
                    PluginOpens.emit(result.response.open)
                    PluginCallResult.Responded(result.response)
                }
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
    ): PluginPanelResult {
        val schema = readSchema(plugin, panel) ?: return PluginPanelResult.Failed(null)
        return when (val result = call(plugin, environment, profile, PluginKind.PanelLoad, panel.script)) {
            PluginCallResult.Unsupported -> PluginPanelResult.Unsupported
            is PluginCallResult.Failed -> PluginPanelResult.Failed(result.message)
            is PluginCallResult.Responded -> {
                val response = result.response
                if (!response.ok) {
                    PluginPanelResult.Failed(response.error)
                } else {
                    PluginPanelResult.Ready(
                        PluginPanelData(
                            schema = schema,
                            values = response.values ?: emptyMap(),
                            items = panelItems(response.items),
                        ),
                    )
                }
            }
        }
    }

    /** Submits a panel's values (or the tapped list item's id under "item") to its script. */
    suspend fun submitPanel(
        plugin: InstalledPlugin,
        panel: PanelContribution,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        values: Map<String, Any?>,
    ): PluginCallResult = call(plugin, environment, profile, PluginKind.PanelSubmit, panel.script, values)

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
     * as the program. Null when the environment cannot host scripts.
     */
    private fun scriptSpec(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        script: String,
    ): LaunchSpec? {
        if (!supportsScripts(environment)) return null
        val files = PluginScriptLaunch.PluginFiles(
            id = plugin.id,
            dir = File(pluginsRoot, plugin.id).resolve(plugin.manifest.version).path,
            // The data directory is created on first use so the read-write bind always has a target.
            dataDir = File(dataRoot, plugin.id).apply { mkdirs() }.path,
        )
        if (!File(files.dir).isDirectory) return null
        // chroot's launch is a su -c command string, not a spec the proot/chroot-ng
        // rewriters can patch, so its script spec is built directly.
        if (environment.runtime == RuntimeKind.Chroot) {
            return PluginScriptLaunch.rootfsChroot(
                paths, appContext.filesDir, environment, profile, files, script,
            )
        }
        val base = environmentLaunchSpec(appContext.filesDir, paths, environment, profile) ?: return null
        return when (environment.runtime) {
            RuntimeKind.Termux -> PluginScriptLaunch.termuxProot(base, files, script)
            RuntimeKind.PRoot, RuntimeKind.Plugin -> PluginScriptLaunch.rootfsProot(base, files, script)
            RuntimeKind.ChrootNg -> PluginScriptLaunch.rootfsChrootNg(base, files, script)
            else -> null
        }
    }

    /**
     * The `runtime.start` call: the script answers, then keeps running as the runtime's
     * supervisor. [PluginRuntimeCall.Ready] carries the live process the caller must close
     * when the runtime stops; a script that exits right after answering still counts as
     * ready — its exit watcher flips the environment back to stopped.
     */
    suspend fun callPersistent(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        kind: PluginKind,
        script: String,
        responseTimeoutMs: Long,
    ): PluginRuntimeCall {
        val spec = try {
            withContext(Dispatchers.IO) { scriptSpec(plugin, environment, null, script) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            return PluginRuntimeCall.Failed(kind = null, message = null)
        } catch (e: RuntimeException) {
            return PluginRuntimeCall.Failed(kind = null, message = null)
        } ?: return PluginRuntimeCall.Unsupported
        return try {
            val request = PluginRequest(
                kind = kind,
                environment = PluginEnvironmentInfo(environment.id, environment.distribution.pluginEnvironment),
            )
            when (val result = PluginScriptRunner.runPersistent(spec, request, responseTimeoutMs)) {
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
    ): PluginRuntimeCall = callPersistentEvents(
        plugin, environment, profile, PluginKind.ServiceStart, service.script,
        responseTimeoutMs = SERVICE_START_RESPONSE_TIMEOUT_MS,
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

    /**
     * [callPersistent] with a [PluginServiceBackend.startService] twist: standard output is
     * JSON Lines, so the first ok-carrying line is the response and every later JSON line
     * reaches [onEvent] while the process stays alive.
     */
    suspend fun callPersistentEvents(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        kind: PluginKind,
        script: String,
        responseTimeoutMs: Long,
        onEvent: (PluginScriptEvent) -> Unit = {},
    ): PluginRuntimeCall {
        val spec = try {
            withContext(Dispatchers.IO) { scriptSpec(plugin, environment, profile, script) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            return PluginRuntimeCall.Failed(kind = null, message = null)
        } catch (e: RuntimeException) {
            return PluginRuntimeCall.Failed(kind = null, message = null)
        } ?: return PluginRuntimeCall.Unsupported
        return try {
            val request = PluginRequest(
                kind = kind,
                environment = PluginEnvironmentInfo(environment.id, environment.distribution.pluginEnvironment),
            )
            when (
                val result = PluginScriptRunner.runPersistentEvents(
                    spec, request, responseTimeoutMs, onEvent = onEvent,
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
