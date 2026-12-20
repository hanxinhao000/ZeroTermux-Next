package dev.zerotermux.plugins.data.program

import android.content.Context
import android.util.Log
import dev.zerotermux.BuildConfig
import dev.zerotermux.common.RepairMode
import dev.zerotermux.environment.EnvironmentSnapshot
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.OsReleaseInfo
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.environment.data.ExportGate
import dev.zerotermux.environment.profileFor
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.PluginManifest
import dev.zerotermux.plugins.ProgramActivation
import dev.zerotermux.plugins.ProgramKey
import dev.zerotermux.plugins.ProgramLimits
import dev.zerotermux.plugins.ProgramRun
import dev.zerotermux.plugins.ProgramSpec
import dev.zerotermux.plugins.ProgramStartReason
import dev.zerotermux.plugins.ProgramState
import dev.zerotermux.plugins.ProgramUnavailableReason
import dev.zerotermux.plugins.PluginCapability
import dev.zerotermux.plugins.data.ExportCallException
import dev.zerotermux.plugins.data.PluginDirs
import dev.zerotermux.plugins.data.PluginHosts
import dev.zerotermux.plugins.data.PluginRegionChains
import dev.zerotermux.plugins.data.PluginRegionRegistry
import dev.zerotermux.plugins.data.PluginRuntime
import dev.zerotermux.plugins.data.PluginScriptLaunch
import dev.zerotermux.plugins.data.PluginStore
import dev.zerotermux.plugins.data.ProgramExports
import dev.zerotermux.plugins.data.rpc.RpcResult
import dev.zerotermux.plugins.data.RegionLinkRunner
import dev.zerotermux.plugins.data.js.JsEngines
import dev.zerotermux.plugins.data.rpc.RpcCodes
import dev.zerotermux.plugins.data.rpc.RpcError
import dev.zerotermux.plugins.data.rpc.RpcHandler
import dev.zerotermux.plugins.data.rpc.RpcReply
import dev.zerotermux.plugins.data.rpc.RpcSession
import dev.zerotermux.plugins.runs.HookSkipReason
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import dev.zerotermux.plugins.host.HostApiCapability
import dev.zerotermux.plugins.host.HostApiCodes
import dev.zerotermux.plugins.host.HostApiEnvironments
import dev.zerotermux.plugins.host.HostApiError
import dev.zerotermux.plugins.host.HostApiEvent
import dev.zerotermux.plugins.host.HostApiEventQueue
import dev.zerotermux.plugins.host.HostApiLogLevel
import dev.zerotermux.plugins.host.HostApiLogSink
import dev.zerotermux.plugins.host.HostApiPluginCalls
import dev.zerotermux.plugins.host.HostApiSessions
import dev.zerotermux.plugins.host.HostEnvironmentInfo
import dev.zerotermux.plugins.host.HostSessionInfo
import dev.zerotermux.plugins.host.data.HostApiContext
import dev.zerotermux.plugins.host.data.PluginStateStore
import dev.zerotermux.plugins.host.data.toWire
import dev.zerotermux.plugins.host.pluginCallDeniedError
import dev.zerotermux.plugins.host.pluginCallDisabledError
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.region.StreamBudgets
import dev.zerotermux.plugins.data.PluginRegionBreaker
import dev.zerotermux.plugins.data.PluginSessionStreams
import dev.zerotermux.plugins.scriptRunsAsRoot
import dev.zerotermux.plugins.scriptWireName
import dev.zerotermux.plugins.scriptsApplyTo
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * The app's protocol 3 program host: builds the instances of every plugin's resident
 * program and connects them to what the app already owns (spec sections 3 and 4). It starts
 * programs when their environment runs, stops them for environment stops, exports, repair
 * mode, plugin changes and the app going to the background, serves their host API calls and
 * feeds their event subscriptions from environment and session changes. The decisions about
 * one instance live in [ProgramInstances]; this class only reports facts to it.
 */
internal class PluginPrograms(
    context: Context,
    private val scope: CoroutineScope,
    private val store: PluginStore,
    private val runtime: PluginRuntime,
    private val profiles: StateFlow<List<RuntimeProfile>>,
    /** The registry the call chains resolve from; programs register their links in it. */
    val registry: PluginRegionRegistry,
    private val limits: ProgramLimits = ProgramLimits(),
    /** The stream links' limits (protocol 3, 6.9); programs are told the per-chunk budget at their handshake. */
    val budgets: StreamBudgets = StreamBudgets(),
    /** Trips on failed and late links; stream links count against it like every other link. */
    private val breaker: PluginRegionBreaker = PluginRegionBreaker(),
) {
    private val app = context.applicationContext
    private val dataRoot = File(app.filesDir, PluginDirs.DATA)
    private val state = PluginStateStore(File(app.filesDir, STATE_DIRECTORY))
    private val ledger = ProgramLedger(File(app.filesDir, LEDGER_FILE))

    @Volatile
    private var snapshot = EnvironmentSnapshot(emptyList())
    private val sessionStarts = ConcurrentHashMap<Long, Long>()
    private lateinit var chains: PluginRegionChains
    private var known = emptyMap<String, Any>()
    private var exporting = emptySet<Long>()

    private val api: HostProgramApi = HostProgramApi(
        scope = scope,
        contextOf = ::contextOf,
        deliver = { key, method, params -> instances.instance(key).notify(method, params) },
        hookNext = { key, params -> chains.onHookNext(key.pluginId, key.environmentId, params) },
        uiUpdate = { key, params -> pages.onUpdate(key, params) },
        surfaceUpdate = { key, params -> surfaces.update(key, params) },
    )

    /** The plugin pages programs supply; the page runner opens and submits them here. */
    val pages: ProgramPages = ProgramPages(instanceOf = { instances.instance(it) }, pluginOf = ::pluginOf)

    /** What programs pushed into interface regions, for the places that draw those regions. */
    val surfaces: ProgramSurfaces = ProgramSurfaces(
        declared = { pluginId, region -> registry.declarations(pluginId).firstOrNull { it.region == region }?.may },
        references = { pluginId ->
            val contributions = pluginOf(pluginId)?.manifest?.contributions
            SurfaceReferences(
                pages = contributions?.let { c -> (c.pages.map { it.id } + c.panels.map { it.id }).toSet() }.orEmpty(),
                actions = contributions?.let { c -> (c.terminalActions.map { it.id } + c.environmentActions.map { it.id }).toSet() }.orEmpty(),
            )
        },
        sessionEnvironment = { id -> snapshot.terminals.firstOrNull { it.id == id }?.environmentId },
    )

    private val launcher: RuntimeProgramLauncher = RuntimeProgramLauncher(
        runtime = runtime,
        scope = scope,
        plugins = { store.plugins.value },
        environments = { snapshot.environments },
        profileOf = { profiles.value.profileFor(it) },
        registry = registry,
        ledger = ledger,
        limits = limits,
        hostVersionCode = BuildConfig.VERSION_CODE,
        hostVersionName = BuildConfig.VERSION_NAME,
        streamLinkBudgetMs = budgets.linkMs,
    )

    private val conditions: ProgramConditions = object : ProgramConditions {
        override fun blocker(key: ProgramKey): ProgramUnavailableReason? = unavailableReason(key)

        override fun programs(environmentId: Long): List<ProgramSpec> {
            val environment = environmentOf(environmentId) ?: return emptyList()
            return store.plugins.value.mapNotNull { plugin ->
                val program = plugin.manifest.contributions.program ?: return@mapNotNull null
                if (!plugin.enabled || !plugin.appliesTo(environment)) return@mapNotNull null
                ProgramSpec(
                    plugin.id,
                    PluginCapability.Background in plugin.manifest.capabilities,
                    program.activation.mapNotNull(::activationOf),
                )
            }
        }

        override fun declaresBackground(pluginId: String): Boolean =
            pluginOf(pluginId)?.manifest?.capabilities?.contains(PluginCapability.Background) == true

        override fun isScriptRegion(pluginId: String, region: RegionId): Boolean =
            pluginOf(pluginId)?.manifest?.intercepts?.any { it.region == region && it.script != null } == true
    }

    val instances: ProgramInstances = ProgramInstances(
        scope = scope,
        launcher = launcher,
        registry = registry,
        api = api,
        conditions = conditions,
        limits = limits,
        listener = { run -> logRun(run) },
    )

    private val exports: ProgramExports = ProgramExports { caller, callee, environment, operation, args ->
        val params = JSONObject()
            .put("operation", operation.id)
            .put("args", toJson(args))
            .put("caller", JSONObject().put("plugin", caller.id).put("version", caller.manifest.version))
        val call = instances.instance(ProgramKey(callee.id, environment.id))
            .call("export/call", params, EXPORT_TIMEOUT_MS, ProgramStartReason.Export)
        when (call) {
            is ProgramCall.NotStarted -> throw ExportCallException.Failed("target program is not available")
            is ProgramCall.Answered -> when (val result = call.result) {
                is RpcResult.Ok -> result.result.takeIf { it != JSONObject.NULL }
                is RpcResult.Error -> throw ExportCallException.Failed(result.error.message)
                RpcResult.TimedOut -> throw ExportCallException.Failed("target program did not answer", timedOut = true)
                RpcResult.Closed -> throw ExportCallException.Failed("target program ended")
            }
        }
    }

    /** How the call chains reach schema 3 links: program instances and one-shot scripts. */
    val links: RegionLinkRunner = object : RegionLinkRunner {
        override suspend fun prepare(pluginId: String, environmentId: Long, region: RegionId, budgetMs: Long): HookSkipReason? =
            when (val start = instances.ensureForRegion(pluginId, environmentId, region, budgetMs)) {
                ProgramStart.Ready -> null
                ProgramStart.NotReady -> HookSkipReason.NotReady
                ProgramStart.Failed -> HookSkipReason.Unavailable
                ProgramStart.Paused -> HookSkipReason.Paused
                is ProgramStart.Unavailable ->
                    if (start.reason == ProgramUnavailableReason.Background) HookSkipReason.Background else HookSkipReason.Unavailable
            }

        override suspend fun invoke(pluginId: String, environmentId: Long, params: JSONObject): RpcResult =
            when (val call = instances.instance(ProgramKey(pluginId, environmentId)).call("hook/invoke", params, null)) {
                is ProgramCall.NotStarted -> RpcResult.Closed
                is ProgramCall.Answered -> call.result
            }

        override suspend fun runScript(
            plugin: InstalledPlugin,
            environment: LinuxEnvironment,
            script: String,
            method: String,
            params: JSONObject,
        ): RpcResult = runOnce(plugin, environment, script, method, params)

        override suspend fun activate(region: RegionId, environmentId: Long, budgetMs: Long) =
            activate(listOf(region), environmentId, budgetMs)

        override fun notify(pluginId: String, environmentId: Long, method: String, params: JSONObject): Boolean =
            instances.instance(ProgramKey(pluginId, environmentId)).notify(method, params)
    }

    /** The app's JS engine for `engine: "js"` stream links, in its isolated process. */
    private val jsEngines = JsEngines(
        context = app,
        scope = scope,
        source = { script -> store.readPackageFile(script.pluginId, script.version, script.path) },
    )

    /** The synchronous links of local sessions' byte streams, run through [links] and [jsEngines]. */
    val streams: PluginSessionStreams = PluginSessionStreams(
        registry = registry,
        links = { links },
        plugins = { store.plugins.value },
        budgets = budgets,
        breaker = breaker,
        log = if (BuildConfig.DEBUG_TOOLS) { line -> Log.d(STREAM_TAG, line) } else null,
        js = jsEngines,
        environmentOf = ::environmentOf,
        scriptLog = { pluginId, line -> Log.i(SCRIPT_LOG_TAG, "$pluginId: $line") },
    )

    /**
     * Starts the programs that activate (`region:`) on any of [regions] in [environmentId],
     * waiting at most [budgetMs] for their handshakes, so the links they register join what
     * is about to run: a call in the region, or a session whose streams they rewrite or watch.
     */
    suspend fun activate(regions: Collection<RegionId>, environmentId: Long, budgetMs: Long) {
        val starts = regions.flatMap { region ->
            conditions.programs(environmentId)
                .filter { ProgramActivation.Region(region) in it.activations }
                .map { it.pluginId to region }
        }.distinctBy { it.first }
        if (starts.isEmpty()) return
        withTimeoutOrNull(budgetMs) {
            coroutineScope {
                for ((pluginId, region) in starts) {
                    launch { instances.ensureForRegion(pluginId, environmentId, region, budgetMs) }
                }
            }
        }
    }

    /**
     * One phase of a one-shot script (spec 2.4, 3.8): the process gets `initialize` and the
     * request back to back without waiting for the first answer, and is ended once the
     * request is answered or the call is cancelled. It may not use the host API.
     */
    private suspend fun runOnce(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        script: String,
        method: String,
        params: JSONObject,
    ): RpcResult {
        val launch = launcher.launchOnce(plugin, environment, script, ProgramStartReason.Call) ?: return RpcResult.Closed
        val session = RpcSession(
            transport = launch.process,
            scope = scope,
            handler = object : RpcHandler {
                override suspend fun onRequest(method: String, params: JSONObject): RpcReply =
                    RpcReply.Err(RpcError(RpcCodes.METHOD_NOT_FOUND, "a one-shot script cannot call the host"))

                override fun onNotification(method: String, params: JSONObject) {}
            },
        )
        launch.process.start({ chunk, offset, length -> session.accept(chunk, offset, length) }, { session.inputEnded() })
        try {
            scope.launch(start = CoroutineStart.UNDISPATCHED) { session.request("initialize", launch.initialize) }
            return session.request(method, params)
        } finally {
            withContext(NonCancellable) {
                session.notify("exit")
                launch.process.closeInput()
                launch.process.terminate()?.let { Log.w(PROGRAM_TAG, "one-shot cleanup failed", it) }
                session.close()
            }
        }
    }

    /**
     * Connects the host to the app: leftover processes of a previous app process end first,
     * then plugin changes, environment changes, repair mode and exports start driving the
     * instances. Called once, by the environment backend that owns the snapshot.
     */
    fun start(environments: StateFlow<EnvironmentSnapshot>, chains: PluginRegionChains) {
        this.chains = chains
        PluginHosts.programExports = exports
        PluginHosts.programs = this
        store.programCleanup = ::onUninstalled
        scope.launch {
            withContext(Dispatchers.IO) { ledger.killLeftovers() }
            launch { store.plugins.collect { onPlugins(it) } }
            launch { environments.collect { onSnapshot(it) } }
            // The engine runs while some enabled plugin links a JS script, loaded before the first chunk.
            launch {
                combine(registry.revision, store.plugins, RepairMode.session) { _, _, repair ->
                    if (repair != null) emptySet() else streams.jsScripts()
                }.distinctUntilChanged().collect(jsEngines::retain)
            }
            launch {
                RepairMode.session.collect { session ->
                    if (session != null) surfaces.clearAll()
                    instances.onRepairModeChanged(session != null)
                }
            }
            // A paused program's data is not shown; a person's restart pushes it again.
            launch {
                instances.states.collect { all ->
                    all.forEach { (key, state) -> if (state == ProgramState.Paused) surfaces.clearInstance(key) }
                }
            }
            launch { ExportGate.exportingIds.collect { onExports(it) } }
        }
    }

    /** The state of every program instance, for the plugin detail page. */
    val states: StateFlow<Map<ProgramKey, ProgramState>> get() = instances.states

    /** A person's restart of one program; forgets a pause and starts it again. */
    /** Hands a tap on an item the program pushed back to it (`surface/activate`), starting the program when it is idle. */
    suspend fun activate(key: ProgramKey, params: JSONObject): ProgramCall =
        instances.instance(key).call("surface/activate", params, null)

    suspend fun restart(key: ProgramKey) {
        instances.instance(key).restart()
    }

    /** The app's activity went on or off screen. */
    fun setForeground(visible: Boolean) = instances.setForeground(visible)

    /** The environment's stop chain finished; its programs shut down before the environment stops. */
    suspend fun beforeEnvironmentStop(environmentId: Long) = instances.beforeEnvironmentStop(environmentId)

    /** Environments were deleted: their programs end and their environment-scoped state goes. */
    fun onEnvironmentsDeleted(ids: Set<Long>) {
        scope.launch {
            for (id in ids) {
                surfaces.clearEnvironment(id)
                instances.onEnvironmentDeleted(id)
                withContext(Dispatchers.IO) { state.deleteEnvironment(id) }
            }
        }
    }

    private suspend fun onUninstalled(pluginId: String) {
        instances.onPluginChanged(pluginId)
        breaker.forget(pluginId)
        withContext(Dispatchers.IO) { state.deletePlugin(pluginId) }
    }

    // -- facts the app reports ------------------------------------------------------

    private suspend fun onPlugins(plugins: List<InstalledPlugin>) {
        chains.refresh()
        val now = plugins.associate { it.id to Triple(it.manifest, it.enabled, it.environments) }
        val changed = (now.keys + known.keys).filter { now[it] != known[it] }
        known = now
        for (id in changed) {
            surfaces.clearPlugin(id)
            instances.onPluginChanged(id)
        }
        if (changed.isNotEmpty()) startOnRunningEnvironments()
    }

    private suspend fun onSnapshot(next: EnvironmentSnapshot) {
        val before = snapshot
        snapshot = next
        for (environment in next.environments) {
            val previous = before.environments.firstOrNull { it.id == environment.id }?.status
            if (previous == environment.status) continue
            if (previous != null && environmentStateWord(previous) != environmentStateWord(environment.status)) {
                api.publish(
                    environment.id, HostApiEvent.EnvironmentState,
                    mapOf("state" to environmentStateWord(environment.status), "previous" to environmentStateWord(previous)),
                )
            }
            if (environment.status == EnvironmentStatus.Running) {
                scope.launch { instances.onEnvironmentStarted(environment.id) }
            }
        }
        publishSessionChanges(before.terminals, next.terminals)
    }

    private fun publishSessionChanges(before: List<TerminalSession>, next: List<TerminalSession>) {
        val old = before.associateBy { it.id }
        val now = next.associateBy { it.id }
        for (session in next) {
            val previous = old[session.id]
            val change = when {
                previous == null -> "opened"
                previous.title != session.title -> "title"
                else -> continue
            }
            publishSession(change, session)
        }
        for (session in before) {
            if (session.id !in now) {
                publishSession("closed", session.copy(exitCode = session.exitCode ?: 0))
                sessionStarts.remove(session.id)
                surfaces.clearSession(session.id)
            }
        }
    }

    private fun publishSession(change: String, session: TerminalSession) {
        api.publish(
            session.environmentId, HostApiEvent.SessionList,
            mapOf("change" to change, "session" to sessionInfo(session).toWire()),
        )
    }

    private suspend fun onExports(now: Set<Long>) {
        val began = now - exporting
        val ended = exporting - now
        exporting = now
        for (id in began) instances.onExportBegan(id)
        if (ended.isNotEmpty()) {
            instances.onExportEnded()
            for (id in ended) {
                if (environmentOf(id)?.status == EnvironmentStatus.Running) {
                    scope.launch { instances.onEnvironmentStarted(id) }
                }
            }
        }
    }

    /** Plugins changed or were enabled: programs that start with an environment that already runs start now. */
    private fun startOnRunningEnvironments() {
        for (environment in snapshot.environments) {
            if (environment.status == EnvironmentStatus.Running) {
                scope.launch { instances.onEnvironmentStarted(environment.id) }
            }
        }
    }

    // -- conditions -------------------------------------------------------------------

    private fun pluginOf(id: String): InstalledPlugin? = store.plugins.value.firstOrNull { it.id == id }

    private fun environmentOf(id: Long): LinuxEnvironment? = snapshot.environments.firstOrNull { it.id == id }

    private fun unavailableReason(key: ProgramKey): ProgramUnavailableReason? {
        val plugin = pluginOf(key.pluginId)
        if (plugin == null || !plugin.enabled || plugin.manifest.contributions.program == null) {
            return ProgramUnavailableReason.Disabled
        }
        if (RepairMode.requested) return ProgramUnavailableReason.RepairMode
        val environment = environmentOf(key.environmentId) ?: return ProgramUnavailableReason.NotApplicable
        if (!plugin.appliesTo(environment)) return ProgramUnavailableReason.NotApplicable
        if (ExportGate.exporting(environment.id)) return ProgramUnavailableReason.Exporting
        // A chroot environment mounts only while it runs, so a program there needs it running.
        if (!runtime.supportsScripts(environment) ||
            (environment.runtime == RuntimeKind.Chroot && environment.status != EnvironmentStatus.Running)
        ) {
            return ProgramUnavailableReason.EnvironmentUnsupported
        }
        if (!plugin.manifest.scriptsApplyTo(environment, profiles.value.profileFor(environment))) {
            return ProgramUnavailableReason.MissingCommand
        }
        return null
    }

    private fun activationOf(word: String): ProgramActivation? = when {
        word == "environment.started" -> ProgramActivation.EnvironmentStarted
        word.startsWith("region:") -> RegionId.parse(word.removePrefix("region:"))?.let { ProgramActivation.Region(it) }
        else -> null
    }

    // -- the host API's backends -------------------------------------------------------------

    private fun contextOf(key: ProgramKey, queue: HostApiEventQueue): HostApiContext? {
        val plugin = pluginOf(key.pluginId) ?: return null
        val environment = environmentOf(key.environmentId) ?: return null
        return HostApiContext(
            pluginId = plugin.id,
            capabilities = capabilitiesOf(plugin.manifest),
            secretNames = plugin.manifest.contributions.secrets.mapTo(HashSet()) { it.name },
            environmentId = environment.id,
            guestDataDir = PluginScriptLaunch.guestDataDir(environment.runtime, plugin.id),
            dataDir = File(dataRoot, plugin.id).apply { mkdirs() },
            environments = environmentsFor(plugin, key.environmentId),
            sessions = sessionsFor(key.environmentId),
            notifier = runtime.hostNotifier,
            clipboard = runtime.hostClipboard,
            vibrator = runtime.hostVibrator,
            ui = runtime.hostUi,
            secrets = runtime.secretProviderFor(plugin.id),
            storage = state,
            calls = callsFor(plugin.id, key.environmentId),
            events = queue,
            log = logSinkFor(key),
        )
    }

    private fun capabilitiesOf(manifest: PluginManifest): Set<HostApiCapability> {
        val words = manifest.hostCapabilities.map { it.wireName } + manifest.schema3Capabilities.map { it.wireName } +
            listOfNotNull("modify-environment".takeIf { manifest.modifyEnvironment })
        return words.mapNotNullTo(HashSet()) { word -> HostApiCapability.entries.firstOrNull { it.wireName == word } }
    }

    private fun environmentInfo(environment: LinuxEnvironment): HostEnvironmentInfo {
        val os = environment.osRelease ?: OsReleaseInfo.EMPTY
        return HostEnvironmentInfo(
            id = environment.id,
            name = environment.customName ?: environment.distribution.name,
            osId = os.id,
            osIdLike = os.idLike,
            osVersionId = os.versionId ?: "",
            runtime = environment.runtime.scriptWireName,
            root = scriptRunsAsRoot(environment.runtime, profiles.value.profileFor(environment)),
            state = environmentStateWord(environment.status),
        )
    }

    private fun environmentsFor(plugin: InstalledPlugin, environmentId: Long) = object : HostApiEnvironments {
        override fun current(): HostEnvironmentInfo =
            environmentInfo(environmentOf(environmentId) ?: throw HostApiError.notFound("environment"))

        override fun list(): List<HostEnvironmentInfo> =
            snapshot.environments.filter { plugin.appliesTo(it) && runtime.supportsScripts(it) }.map(::environmentInfo)
    }

    private fun sessionInfo(session: TerminalSession) = HostSessionInfo(
        id = session.id,
        number = session.number,
        environmentId = session.environmentId,
        title = session.title,
        // The session records carry no origin yet: a labelled session is a plugin run's, the rest are the person's.
        origin = if (session.title != null) "plugin" else "person",
        startedAt = sessionStarts.computeIfAbsent(session.id) { System.currentTimeMillis() },
        ended = session.exitCode != null,
    )

    private fun sessionsFor(environmentId: Long) = object : HostApiSessions {
        override fun get(id: Long): HostSessionInfo? =
            snapshot.terminals.firstOrNull { it.id == id && it.environmentId == environmentId }?.let(::sessionInfo)

        override fun list(): List<HostSessionInfo> =
            snapshot.terminals.filter { it.environmentId == environmentId }.map(::sessionInfo)
    }

    private fun callsFor(pluginId: String, environmentId: Long) = HostApiPluginCalls { target, operation, args ->
        val caller = pluginOf(pluginId) ?: throw HostApiError.notFound("plugin")
        val environment = environmentOf(environmentId) ?: throw HostApiError.notFound("environment")
        try {
            runtime.callExport(caller, environment, target, operation, args)
        } catch (e: ExportCallException.Denied) {
            throw pluginCallDeniedError(e.denial)
        } catch (e: ExportCallException.Disabled) {
            throw pluginCallDisabledError()
        } catch (e: ExportCallException.Failed) {
            throw HostApiError(if (e.timedOut) HostApiCodes.TIMEOUT else HostApiCodes.PLUGIN_FAILED, e.message ?: "call failed")
        }
    }

    private fun logSinkFor(key: ProgramKey) = HostApiLogSink { level, message, data, dropped ->
        val line = "${key.pluginId}@${key.environmentId}: $message" +
            (data?.let { " $it" } ?: "") + (if (dropped > 0) " ($dropped earlier lines dropped)" else "")
        when (level) {
            HostApiLogLevel.Debug -> Log.d(PROGRAM_TAG, line)
            HostApiLogLevel.Info -> Log.i(PROGRAM_TAG, line)
            HostApiLogLevel.Warn -> Log.w(PROGRAM_TAG, line)
            HostApiLogLevel.Error -> Log.e(PROGRAM_TAG, line)
        }
    }

    private fun logRun(run: ProgramRun) {
        val line = "${run.key.pluginId}@${run.key.environmentId} ended ${run.end} after handshake " +
            "${run.handshakeMs}ms exit=${run.exitCode}"
        if (run.end.isCrash) Log.w(PROGRAM_TAG, line + " stderr=" + run.stderrTail.takeLast(400)) else Log.i(PROGRAM_TAG, line)
    }

    private companion object {
        const val TAG = "PluginPrograms"
        const val PROGRAM_TAG = "PluginProgram"
        const val STREAM_TAG = "ZtStreamLinks"

        /** What JS intercept scripts log with `zt.log`, and why they failed. */
        const val SCRIPT_LOG_TAG = "ZtPluginJs"
        const val STATE_DIRECTORY = "plugin-state"
        const val LEDGER_FILE = "program-ledger.txt"
        const val EXPORT_TIMEOUT_MS = 60_000L
    }
}
