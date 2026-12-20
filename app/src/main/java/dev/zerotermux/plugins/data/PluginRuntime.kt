package dev.zerotermux.plugins.data

import android.content.Context
import android.util.Log
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.OsReleaseInfo
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.data.canReadSharedStorage
import dev.zerotermux.environment.data.environmentFilesPresent
import dev.zerotermux.environment.data.environmentLaunchSpec
import dev.zerotermux.environment.data.environmentRootfsDir
import dev.zerotermux.environment.data.pluginScriptSessionAllowed
import dev.zerotermux.environment.data.termuxEnvDir
import dev.zerotermux.environment.data.uiLocaleTag
import org.json.JSONObject
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.PanelContribution
import dev.zerotermux.plugins.PanelSchema
import dev.zerotermux.plugins.PluginCallResult
import dev.zerotermux.plugins.PluginEnvironmentInfo
import dev.zerotermux.plugins.PluginKind
import dev.zerotermux.plugins.PluginPanelData
import dev.zerotermux.plugins.PluginPanelResult
import dev.zerotermux.plugins.PluginSessionContext
import dev.zerotermux.plugins.PluginTerminalContext
import dev.zerotermux.plugins.PluginUiUpdate
import dev.zerotermux.plugins.ServiceContribution
import dev.zerotermux.plugins.PluginRequest
import dev.zerotermux.plugins.PluginResponse
import dev.zerotermux.plugins.PluginScriptEvent
import dev.zerotermux.plugins.PluginScriptResult
import dev.zerotermux.plugins.SCRIPT_HOST_RUNTIMES
import dev.zerotermux.plugins.ScriptFailure
import dev.zerotermux.plugins.ScriptFailureKind
import dev.zerotermux.plugins.canModifyEnvironment
import dev.zerotermux.plugins.deps.PluginCallDenyReason
import dev.zerotermux.plugins.deps.PluginCallVerdict
import dev.zerotermux.plugins.deps.PluginDepNode
import dev.zerotermux.plugins.deps.pluginCallPermitted
import dev.zerotermux.plugins.host.HostCallException
import dev.zerotermux.plugins.host.HostClipboard
import dev.zerotermux.plugins.host.HostNotifier
import dev.zerotermux.plugins.host.HostVibrator
import dev.zerotermux.plugins.host.PluginCallForwarder
import dev.zerotermux.plugins.host.PluginHostChannelConfig
import dev.zerotermux.plugins.host.PluginHostUi
import dev.zerotermux.plugins.host.PluginSecretProvider
import dev.zerotermux.plugins.host.data.PluginHostChannel
import dev.zerotermux.plugins.host.data.PluginHostClipboard
import dev.zerotermux.plugins.host.data.PluginHostFifo
import dev.zerotermux.plugins.host.data.PluginHostNotifier
import dev.zerotermux.plugins.host.data.PluginHostVibrator
import dev.zerotermux.plugins.runs.PluginRunOutcome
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
    private val pluginDataCache = PluginDataCache()

    @Volatile
    var runRecords: PluginRunRecords? = PluginHosts.runRecords(appContext)

    @Volatile
    var hostUi: PluginHostUi? = null
        get() = field ?: PluginHosts.hostUi

    @Volatile
    var secrets: PluginSecrets? = null
        get() = field ?: PluginHosts.secrets

    @Volatile
    var callForwarder: PluginCallForwarder? = null

    @Volatile
    var installedPluginsProvider: () -> List<InstalledPlugin> = {
        PluginHosts.store(appContext).plugins.value
    }

    @Volatile
    var profileProvider: (LinuxEnvironment) -> RuntimeProfile? = { env ->
        PluginHosts.profileProvider(env)
    }

    @Volatile
    var hostNotifier: HostNotifier = PluginHostNotifier(appContext, "Plugins")

    @Volatile
    var hostClipboard: HostClipboard = PluginHostClipboard(appContext)

    @Volatile
    var hostVibrator: HostVibrator = PluginHostVibrator(appContext)

    /**
     * Starts a per-run FIFO host-call channel for [plugin] inside [environment], returning
     * the channel and the `ZT_HOST_REQ`/`ZT_HOST_RES` environment pairs for the launch spec.
     * Throws [IOException] if the FIFOs cannot be created.
     */
    internal fun openHostChannel(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
    ): Pair<PluginHostChannel, Map<String, String>> {
        val dataDir = File(dataRoot, plugin.id).apply { mkdirs() }
        val guestDataDir = PluginScriptLaunch.guestDataDir(environment.runtime, plugin.id)
        val fifos = PluginHostFifo.create(dataDir, guestDataDir)
        val secretProvider = secretProviderFor(plugin.id)
        val config = PluginHostChannelConfig(
            pluginId = plugin.id,
            allowed = plugin.manifest.hostCapabilities,
            guestDataDir = guestDataDir,
            dataDir = dataDir,
            notify = hostNotifier,
            clipboard = hostClipboard,
            vibrator = hostVibrator,
            ui = hostUi,
            forwarder = callForwarder ?: interPluginForwarder(plugin, environment),
            secrets = secretProvider,
        )
        val channel = try {
            // The FIFOs own their directory; the channel only sees the transport, so
            // directory removal rides the channel's close through onClosed.
            PluginHostChannel(config, fifos.transport, onClosed = fifos::close)
        } catch (t: Throwable) {
            fifos.close()
            throw t
        }
        return channel to fifos.env
    }

    /** Reads [pluginId]'s secrets for a script or program; null when the app has no secret storage wired. */
    internal fun secretProviderFor(pluginId: String): PluginSecretProvider? = secrets?.let { store ->
        PluginSecretProvider { name ->
            try {
                store.read(pluginId, name)
            } catch (e: PluginSecretUnreadable) {
                throw HostCallException("secret '$name' cannot be opened; enter it again", "secret-unreadable")
            } catch (e: IllegalArgumentException) {
                throw HostCallException("invalid secret name")
            }
        }
    }

    private fun interPluginForwarder(
        caller: InstalledPlugin,
        environment: LinuxEnvironment,
    ): PluginCallForwarder = PluginCallForwarder { targetId, operationId, args ->
        callExport(caller, environment, targetId, operationId, args)
    }

    /**
     * Runs [operationId], an export of [targetId], for [caller] in [environment], whichever
     * protocol each side speaks: a program-served export goes to the target's resident
     * program, anything else runs the target's script as a protocol 2 call. Both host call
     * channels (the FIFO for schema 2 callers, the host API for programs) come through here,
     * so the dependency rules exist once. Refusals and failures are [ExportCallException]s.
     */
    internal suspend fun callExport(
        caller: InstalledPlugin,
        environment: LinuxEnvironment,
        targetId: String,
        operationId: String,
        args: Map<String, Any?>,
    ): Any? {
        val callee = installedPluginsProvider().firstOrNull { it.id == targetId }
        val verdict = pluginCallPermitted(
            callerId = caller.id,
            callerDependencies = caller.manifest.dependencies,
            callee = callee?.let { PluginDepNode(it.id, it.manifest.version, it.manifest.dependencies) },
            calleeOperations = callee?.manifest?.exports?.mapTo(HashSet()) { it.id }.orEmpty(),
            operation = operationId,
        )
        if (verdict is PluginCallVerdict.Denied) {
            throw ExportCallException.Denied(
                verdict.reason,
                when (verdict.reason) {
                    PluginCallDenyReason.UnknownPlugin -> "unknown plugin: $targetId"
                    PluginCallDenyReason.NotDeclared -> "dependency not declared: $targetId"
                    PluginCallDenyReason.VersionTooLow -> "dependency version too low: $targetId"
                    PluginCallDenyReason.NotExported -> "operation not exported: $operationId"
                },
            )
        }
        val activeCallee = callee!!
        if (!activeCallee.enabled) throw ExportCallException.Disabled("target plugin is disabled: $targetId")
        val operation = activeCallee.manifest.exports.first { it.id == operationId }
        if (operation.program) {
            val programs = PluginHosts.programExports
                ?: throw ExportCallException.Failed("programs are not available")
            return programs.call(caller, activeCallee, environment, operation, args)
        }
        if (activeCallee.manifest.schema >= 3) {
            // A schema 3 script speaks protocol 3 once-runs, which the runtime does not start yet.
            throw ExportCallException.Failed("one-shot exports of schema 3 plugins are not supported")
        }
        return when (
            val result = call(
                plugin = activeCallee,
                environment = environment,
                profile = profileProvider(environment),
                kind = PluginKind.Call,
                script = operation.script,
                values = args,
                timeoutMs = INTER_PLUGIN_CALL_TIMEOUT_MS,
                contributionId = operationId,
            )
        ) {
            is PluginCallResult.Responded -> {
                val response = result.response
                if (!response.ok) throw ExportCallException.Failed(response.error ?: "operation failed")
                response.content ?: response.values ?: response.text
            }
            is PluginCallResult.Failed ->
                throw ExportCallException.Failed(result.message ?: "operation failed")
            PluginCallResult.Unsupported -> throw ExportCallException.Failed("environment does not support plugins")
        }
    }

    /** Whether [environment] can host plugin scripts: real files on a runtime with a script launch. */
    override fun supportsScripts(environment: LinuxEnvironment): Boolean =
        environment.runtime in SCRIPT_HOST_RUNTIMES &&
            environmentFilesPresent(appContext.filesDir, environment)

    /**
     * One script call. [kind] picks the default timeout unless [timeoutMs] overrides it —
     * the `runtime.*` and `task.run` kinds have no default because their callers decide.
     * [values] is the request payload (form values, the selected panel item). [terminal]
     * and [session] are the request context the caller supplies — null when the call has
     * none. Event lines the script prints reach [onEvent] and `{"ui": ...}` page updates
     * reach [onUi] while it runs. The plugin must be enabled and apply to [environment] —
     * the callers filter contributions, this does not check again. An `environment` change
     * in the response is refused unless the plugin declared `modify-environment`.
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
        terminal: PluginTerminalContext? = null,
        session: PluginSessionContext? = null,
        onUi: (PluginUiUpdate) -> Unit = {},
        contributionId: String? = null,
    ): PluginCallResult {
        val request = pluginRequest(environment, profile, kind, values, terminal, session)
        val requestJson = PluginScriptProtocol.encodeRequest(request)
        val runCall = runRecords?.begin(plugin.id, kind, contributionId, environment.id, requestJson)
        var channel: PluginHostChannel? = null
        // Building the spec touches the filesystem (rootfs checks, resolv.conf, the data
        // directory), so it runs on the IO dispatcher like the process spawn itself. The
        // request's ZT_* variables ride the same spec as environment pairs.
        val spec = try {
            withContext(Dispatchers.IO) {
                val (opened, hostEnv) = openHostChannel(plugin, environment)
                channel = opened
                scriptSpec(
                    plugin, environment, profile, script,
                    PluginScriptProtocol.environmentVariables(request) + hostEnv,
                )
            }
        } catch (e: CancellationException) {
            channel?.close()
            runCall?.let { runRecords?.end(it, PluginRunOutcome.Cancelled) }
            throw e
        } catch (e: IOException) {
            channel?.close()
            runCall?.let { runRecords?.end(it, PluginRunOutcome.Failed, error = e.message) }
            // Launch errors are internal; the interface words the failure itself.
            return PluginCallResult.Failed(kind = null, message = null)
        } catch (e: RuntimeException) {
            channel?.close()
            runCall?.let { runRecords?.end(it, PluginRunOutcome.Failed, error = e.message) }
            return PluginCallResult.Failed(kind = null, message = null)
        }
        if (spec == null) {
            channel?.close()
            runCall?.let { runRecords?.end(it, PluginRunOutcome.Failed, error = "unsupported") }
            return PluginCallResult.Unsupported
        }
        return try {
            val timeout = timeoutMs
                ?: PluginScriptProtocol.defaultTimeoutMs(kind)
                ?: error("plugin call $kind has no timeout")
            when (
                val result = PluginScriptRunner.run(
                    spec, requestJson, timeout,
                    onEvent = onEvent, onUi = onUi,
                )
            ) {
                is PluginScriptResult.Responded -> {
                    val response = result.response
                    // The refusal is computed only when the response asks for a change;
                    // a null here means either no request or an accepted one.
                    val refusal = response.environment
                        ?.let { environmentChangeRefusal(plugin, environment) }
                    if (refusal != null) {
                        Log.w(
                            TAG,
                            "plugin=${plugin.id} kind=${kind.wireName} environment change refused: $refusal",
                        )
                        runCall?.let {
                            runRecords?.end(
                                it,
                                PluginRunOutcome.Failed,
                                failureKind = ScriptFailureKind.InvalidJson,
                                error = refusal,
                                response = PluginScriptProtocol.encodeResponse(response),
                            )
                        }
                        PluginCallResult.Failed(ScriptFailureKind.InvalidJson, null)
                    } else {
                        runCall?.let {
                            runRecords?.end(
                                it,
                                if (response.ok) PluginRunOutcome.Succeeded else PluginRunOutcome.Failed,
                                exitCode = if (response.ok) 0 else null,
                                error = if (response.ok) null else response.error,
                                response = PluginScriptProtocol.encodeResponse(response),
                            )
                        }
                        PluginCallResult.Responded(response)
                    }
                }
                is PluginScriptResult.Failed -> {
                    logScriptFailure(plugin, kind, result.failure)
                    val scriptError = result.failure.response?.error?.takeIf { it.isNotBlank() }
                    runCall?.let {
                        runRecords?.end(
                            it,
                            PluginRunOutcome.Failed,
                            failureKind = result.failure.kind,
                            exitCode = result.failure.exitCode,
                            error = scriptError ?: result.failure.detail,
                            stderrTail = result.failure.stderrTail,
                            response = result.failure.response?.let(PluginScriptProtocol::encodeResponse),
                        )
                    }
                    // The interface words failures itself per ScriptFailureKind; the
                    // message carries only the script's declared error, never raw
                    // engine stderr — that stays in the log.
                    PluginCallResult.Failed(result.failure.kind, scriptError)
                }
            }
        } catch (e: CancellationException) {
            runCall?.let { runRecords?.end(it, PluginRunOutcome.Cancelled) }
            throw e
        } catch (e: IOException) {
            runCall?.let { runRecords?.end(it, PluginRunOutcome.Failed, error = e.message) }
            PluginCallResult.Failed(kind = null, message = null)
        } catch (e: RuntimeException) {
            runCall?.let { runRecords?.end(it, PluginRunOutcome.Failed, error = e.message) }
            PluginCallResult.Failed(kind = null, message = null)
        } finally {
            channel?.close()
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
                contributionId = panel.id,
            )
        ) {
            PluginCallResult.Unsupported -> PluginPanelResult.Unsupported
            is PluginCallResult.Failed -> PluginPanelResult.Failed(result.message, result.kind.failureId, result.kind)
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

    /**
     * `data.load` for a dynamic `colorSchemes`/`extraKeys` contribution: the script
     * generates the data file's content for [environment], with [contributionId] and
     * [values] telling it which entry to produce. The answer is cached per environment
     * and replayed until the plugin version or the environment's script-visible
     * identity changes — see [PluginDataCache].
     */
    suspend fun loadPluginData(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        contributionId: String,
        script: String,
        values: Map<String, Any?> = emptyMap(),
        terminal: PluginTerminalContext? = null,
        session: PluginSessionContext? = null,
    ): PluginCallResult {
        val key = pluginDataCacheKey(plugin, contributionId, environment, profile, values)
        pluginDataCache.get(key)?.let { cached ->
            // A cached answer still faces the environment-change gate: replaying it must
            // not smuggle a refused modification past the check a fresh response gets.
            val refusal = cached.environment
                ?.let { environmentChangeRefusal(plugin, environment) }
            return if (refusal != null) {
                PluginCallResult.Failed(ScriptFailureKind.InvalidJson, null)
            } else {
                PluginCallResult.Responded(cached)
            }
        }
        val result = call(
            plugin, environment, profile, PluginKind.DataLoad, script, values,
            terminal = terminal, session = session,
            contributionId = contributionId,
        )
        if (result is PluginCallResult.Responded &&
            result.response.ok && result.response.data != null
        ) {
            pluginDataCache.put(key, result.response)
        }
        return result
    }

    /**
     * The [PluginDataCache] key for one `data.load` call: the plugin and contribution,
     * the environment id, the plugin version, and a fingerprint of everything the
     * script can see of the environment — os-release identity, runtime, profile and
     * root — plus the request values. A plugin update or an environment change
     * produces a different key, which is the invalidation.
     */
    private fun pluginDataCacheKey(
        plugin: InstalledPlugin,
        contributionId: String,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        values: Map<String, Any?>,
    ): String {
        val fingerprint = listOf(
            environment.osRelease?.id,
            environment.osRelease?.versionId,
            environment.osRelease?.idLike?.joinToString(" "),
            environment.runtime.name,
            environment.profileId,
            scriptRunsAsRoot(environment.runtime, profile).toString(),
        ).joinToString("|") { it ?: "" }
        return "${plugin.id}|${plugin.manifest.version}|$contributionId|" +
            "${environment.id}|$fingerprint|${valuesJson(values)}"
    }

    /** The request values as canonical JSON for cache keys; order variance only misses. */
    private fun valuesJson(values: Map<String, Any?>): String {
        val json = JSONObject()
        for ((key, value) in values) json.put(key, JSONObject.wrap(value))
        return json.toString()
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
            val text = try {
                file.takeIf { it.isFile }?.readText()
            } catch (e: IOException) {
                // The caller reports a missing or invalid schema the same way; the log
                // keeps "the file is there but unreadable" distinguishable from both.
                Log.w(TAG, "plugin=${plugin.id} panel schema '${panel.schema}' could not be read", e)
                null
            } ?: return@withContext null
            text.let(PluginDataFiles::parsePanelSchema)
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
        // This is the single entry every plugin session launch passes through,
        // so the session check lives here for every runtime: an export packing
        // the environment refuses scripts outright, and chroot's launch — a su
        // stdin script the proot/chroot-ng rewriters cannot patch — is built
        // directly after the lifecycle and ownership-restore rules pass, since
        // ruri mounts are torn down only by the environment's own lifecycle.
        val envDir = environmentRootfsDir(appContext.filesDir, environment).parentFile
            ?: return null
        if (!pluginScriptSessionAllowed(
                envDir, environment, viaSessionRecord = requestFile != null,
            )
        ) {
            return null
        }
        if (environment.runtime == RuntimeKind.Chroot) {
            return PluginScriptLaunch.rootfsChroot(
                suPaths, appContext.filesDir, environment, profile, files, script,
                extraEnv, requestFile,
            )
        }
        val base = withContext(Dispatchers.IO) {
            environmentLaunchSpec(
                appContext.filesDir,
                suPaths,
                environment,
                profile,
                sharedStorageReadable = canReadSharedStorage(appContext),
            )
        } ?: return null
        return when (environment.runtime) {
            RuntimeKind.Termux, RuntimeKind.PRoot, RuntimeKind.Plugin ->
                withContext(Dispatchers.IO) {
                    prootPluginLaunchSpec(
                        appContext.filesDir, base, environment, files, script, extraEnv, requestFile,
                    )
                }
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
        terminal: PluginTerminalContext? = null,
        session: PluginSessionContext? = null,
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
        terminal = terminal,
        session = session,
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
        values: Map<String, Any?> = emptyMap(),
        terminal: PluginTerminalContext? = null,
        session: PluginSessionContext? = null,
        onEvent: (PluginScriptEvent) -> Unit = {},
        onUi: (PluginUiUpdate) -> Unit = {},
        contributionId: String? = null,
    ): PluginRuntimeCall {
        val request = pluginRequest(environment, profile, kind, values, terminal, session)
        val requestJson = PluginScriptProtocol.encodeRequest(request)
        val runCall = runRecords?.begin(plugin.id, kind, contributionId, environment.id, requestJson)
        var channel: PluginHostChannel? = null
        val spec = try {
            withContext(Dispatchers.IO) {
                val (opened, hostEnv) = openHostChannel(plugin, environment)
                channel = opened
                scriptSpec(
                    plugin, environment, profile, script,
                    PluginScriptProtocol.environmentVariables(request) + hostEnv,
                )
            }
        } catch (e: CancellationException) {
            channel?.close()
            runCall?.let { runRecords?.end(it, PluginRunOutcome.Cancelled) }
            throw e
        } catch (e: IOException) {
            channel?.close()
            runCall?.let { runRecords?.end(it, PluginRunOutcome.Failed, error = e.message) }
            return PluginRuntimeCall.Failed(kind = null, message = null)
        } catch (e: RuntimeException) {
            channel?.close()
            runCall?.let { runRecords?.end(it, PluginRunOutcome.Failed, error = e.message) }
            return PluginRuntimeCall.Failed(kind = null, message = null)
        }
        if (spec == null) {
            channel?.close()
            runCall?.let { runRecords?.end(it, PluginRunOutcome.Failed, error = "unsupported") }
            return PluginRuntimeCall.Unsupported
        }
        return try {
            when (
                val result = PluginScriptRunner.runPersistent(
                    spec, requestJson, responseTimeoutMs,
                    mayExitAfterAnswer = kind == PluginKind.UiLoad,
                    onEvent = onEvent, onUi = onUi,
                )
            ) {
                is PluginScriptRunner.PersistentScriptResult.Ready -> {
                    val refusal = result.response.environment
                        ?.let { environmentChangeRefusal(plugin, environment) }
                    if (refusal != null) {
                        Log.w(
                            TAG,
                            "plugin=${plugin.id} kind=${kind.wireName} environment change refused: $refusal",
                        )
                        channel?.close()
                        result.call.close()?.let {
                            Log.w(TAG, "plugin=${plugin.id} refused-call cleanup: $it")
                        }
                        runCall?.let {
                            runRecords?.end(
                                it,
                                PluginRunOutcome.Failed,
                                failureKind = ScriptFailureKind.InvalidJson,
                                error = refusal,
                                response = PluginScriptProtocol.encodeResponse(result.response),
                            )
                        }
                        PluginRuntimeCall.Failed(ScriptFailureKind.InvalidJson, null)
                    } else {
                        channel?.let { opened -> result.call.addOnClose { opened.close() } }
                        runCall?.let {
                            runRecords?.end(
                                it,
                                PluginRunOutcome.Succeeded,
                                exitCode = 0,
                                response = PluginScriptProtocol.encodeResponse(result.response),
                            )
                        }
                        PluginOpens.emit(result.response.open)
                        PluginRuntimeCall.Ready(result.response, result.call)
                    }
                }
                is PluginScriptRunner.PersistentScriptResult.Failed -> {
                    channel?.close()
                    logScriptFailure(plugin, kind, result.failure)
                    val msg = result.failure.response?.error?.takeIf { it.isNotBlank() }
                        ?: result.failure.response?.message?.takeIf { it.isNotBlank() }
                    runCall?.let {
                        runRecords?.end(
                            it,
                            PluginRunOutcome.Failed,
                            failureKind = result.failure.kind,
                            exitCode = result.failure.exitCode,
                            error = msg ?: result.failure.detail,
                            stderrTail = result.failure.stderrTail,
                            response = result.failure.response?.let(PluginScriptProtocol::encodeResponse),
                        )
                    }
                    PluginRuntimeCall.Failed(result.failure.kind, msg)
                }
            }
        } catch (e: CancellationException) {
            channel?.close()
            runCall?.let { runRecords?.end(it, PluginRunOutcome.Cancelled) }
            throw e
        } catch (e: IOException) {
            channel?.close()
            runCall?.let { runRecords?.end(it, PluginRunOutcome.Failed, error = e.message) }
            PluginRuntimeCall.Failed(kind = null, message = null)
        } catch (e: RuntimeException) {
            channel?.close()
            runCall?.let { runRecords?.end(it, PluginRunOutcome.Failed, error = e.message) }
            PluginRuntimeCall.Failed(kind = null, message = null)
        }
    }

    /**
     * Starts a resident line-streaming script (such as `terminalStatus`) with a host-call
     * channel bound for its lifetime; null when [environment] cannot host scripts.
     */
    suspend fun startResident(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        kind: PluginKind,
        script: String,
        session: PluginSessionContext? = null,
        terminal: PluginTerminalContext? = null,
        onLine: (String) -> Unit,
    ): PluginScriptRunner.PersistentScriptCall? {
        val request = pluginRequest(environment, profile, kind, emptyMap(), terminal, session)
        val requestJson = PluginScriptProtocol.encodeRequest(request)
        var channel: PluginHostChannel? = null
        val spec = try {
            withContext(Dispatchers.IO) {
                val (opened, hostEnv) = openHostChannel(plugin, environment)
                channel = opened
                scriptSpec(
                    plugin, environment, profile, script,
                    PluginScriptProtocol.environmentVariables(request) + hostEnv,
                )
            }
        } catch (e: CancellationException) {
            channel?.close()
            throw e
        } catch (e: IOException) {
            channel?.close()
            return null
        } catch (e: RuntimeException) {
            channel?.close()
            return null
        }
        if (spec == null) {
            channel?.close()
            return null
        }
        return try {
            val call = PluginScriptRunner.startResident(spec, requestJson, onLine = onLine)
            channel?.let { opened -> call.addOnClose { opened.close() } }
            call
        } catch (e: CancellationException) {
            channel?.close()
            throw e
        } catch (e: IOException) {
            channel?.close()
            null
        } catch (e: RuntimeException) {
            channel?.close()
            null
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
        contributionId = service.id,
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
            contributionId = service.id,
        )
    }

    private companion object {
        const val TAG = "PluginRuntime"
        const val LOGGED_STDERR_CHARS = 3_000
        /**
         * Bound for one inter-plugin `call`: the caller's script blocks on the host
         * channel while it runs, so the operation gets a task-scale budget rather than
         * an interactive one — [PluginKind.Call] deliberately has no protocol default.
         */
        const val INTER_PLUGIN_CALL_TIMEOUT_MS = 60_000L
    }
}

/**
 * The outcome of [PluginRuntime.callPersistent]. */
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

/**
 * Why [plugin] may not ask to change [environment], or null when it may: the plugin
 * must be enabled, apply to the environment, and declare `modify-environment`. The
 * capability check compares the enum name because the manifest parser owns the enum
 * value (parallel task); until it lands no plugin can hold it, so every environment
 * change is refused — the safe default. [hasCapability] is a parameter so tests can
 * exercise the enabled/applies-to half before the enum entry exists.
 */
internal fun environmentChangeRefusal(
    plugin: InstalledPlugin,
    environment: LinuxEnvironment,
    hasCapability: Boolean = plugin.canModifyEnvironment(),
): String? = when {
    !plugin.enabled -> "plugin is disabled"
    !plugin.appliesTo(environment) -> "plugin does not apply to environment ${environment.id}"
    !hasCapability -> "plugin lacks the modify-environment capability"
    else -> null
}

/**
 * The `data.load` answer cache: one entry per composite key built by
 * [PluginRuntime.pluginDataCacheKey], so a plugin update or an environment change
 * simply misses instead of needing explicit invalidation. Bounded — past
 * [MAX_ENTRIES] the map resets; generated files are small and reload cheaply.
 */
internal class PluginDataCache {
    private val entries = LinkedHashMap<String, PluginResponse>()

    @Synchronized
    fun get(key: String): PluginResponse? = entries[key]

    @Synchronized
    fun put(key: String, response: PluginResponse) {
        if (entries.size >= MAX_ENTRIES) entries.clear()
        entries[key] = response
    }

    @Synchronized
    fun clear() = entries.clear()

    private companion object {
        const val MAX_ENTRIES = 64
    }
}

/**
 * Ensures the PRoot plugin mountpoints exist on the host root with 0700 permissions before
 * building the PRoot [LaunchSpec], repairing any 000 placeholder directories left behind by
 * earlier sessions.
 */
internal fun prootPluginLaunchSpec(
    filesDir: File,
    base: LaunchSpec,
    environment: LinuxEnvironment,
    files: PluginScriptLaunch.PluginFiles,
    script: String,
    extraEnv: Map<String, String> = emptyMap(),
    requestFile: String? = null,
): LaunchSpec {
    val hostRoot = when (environment.runtime) {
        RuntimeKind.Termux -> termuxEnvDir(filesDir, environment.id)
        RuntimeKind.PRoot, RuntimeKind.Plugin -> environmentRootfsDir(filesDir, environment)
        else -> error("not a PRoot plugin runtime: ${environment.runtime}")
    }
    PluginScriptLaunch.ensureMountPoints(hostRoot, environment.runtime, files.id)
    return when (environment.runtime) {
        RuntimeKind.Termux -> PluginScriptLaunch.termuxProot(base, files, script, extraEnv, requestFile)
        else -> PluginScriptLaunch.rootfsProot(base, files, script, extraEnv, requestFile)
    }
}

/**
 * Removes [pluginId]'s mountpoints from every environment whose files the app owns: the Termux
 * environment's apps directory and PRoot rootfs. Chroot rootfs mountpoints are created by root and are not touched.
 */
internal fun removePluginMountPoints(filesDir: File, environments: List<LinuxEnvironment>, pluginId: String) {
    for (environment in environments) {
        val hostRoot = when (environment.runtime) {
            RuntimeKind.Termux -> termuxEnvDir(filesDir, environment.id)
            RuntimeKind.PRoot, RuntimeKind.Plugin -> environmentRootfsDir(filesDir, environment)
            else -> continue
        }
        if (hostRoot.isDirectory) PluginScriptLaunch.removeMountPoints(hostRoot, environment.runtime, pluginId)
    }
}
