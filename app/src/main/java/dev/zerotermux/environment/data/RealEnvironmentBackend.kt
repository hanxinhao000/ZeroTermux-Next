package dev.zerotermux.environment.data

import android.content.Context
import android.content.SharedPreferences
import android.system.ErrnoException
import android.system.Os
import android.util.Log
import androidx.core.content.edit
import dev.zerotermux.common.RepairMode
import dev.zerotermux.common.deleteTree
import dev.zerotermux.common.listDirEntries
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentActivity
import dev.zerotermux.environment.EnvironmentCreation
import dev.zerotermux.environment.EnvironmentFailure
import dev.zerotermux.environment.EnvironmentRecordsFailure
import dev.zerotermux.environment.EnvironmentSnapshot
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.FIRST_USER_ENVIRONMENT_ID
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.label
import dev.zerotermux.environment.OsReleaseInfo
import dev.zerotermux.environment.PluginRuntimeRef
import dev.zerotermux.environment.RootfsInstall
import dev.zerotermux.environment.RootfsSource
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeSupport
import dev.zerotermux.environment.SuDiagnostics
import dev.zerotermux.environment.SuFailureKind
import dev.zerotermux.environment.SuStep
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.environment.cardStatus
import dev.zerotermux.environment.profileFor
import dev.zerotermux.environment.suFailureKind
import dev.zerotermux.environment.suOutputHead
import dev.zerotermux.environment.switchableRuntimes
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.PluginCallResult
import dev.zerotermux.plugins.PluginKind
import dev.zerotermux.plugins.PluginServices
import dev.zerotermux.plugins.PluginSessionContext
import dev.zerotermux.plugins.data.RegionCall
import dev.zerotermux.plugins.region.RegionCallOrigin
import dev.zerotermux.plugins.scriptRunsAsRoot
import dev.zerotermux.plugins.scriptWireName
import org.json.JSONArray
import org.json.JSONObject
import dev.zerotermux.plugins.RuntimeContribution
import dev.zerotermux.plugins.data.PluginDirs
import dev.zerotermux.plugins.data.PluginEntryStore
import dev.zerotermux.plugins.data.PluginHosts
import dev.zerotermux.plugins.data.PluginLifecycleHooks
import dev.zerotermux.plugins.data.PluginRegionChains
import dev.zerotermux.plugins.data.PLUGIN_HOOK_TRACES_DIR
import dev.zerotermux.plugins.data.PluginHookTraces
import dev.zerotermux.plugins.data.PluginRuntime
import dev.zerotermux.plugins.data.program.PluginPrograms
import dev.zerotermux.plugins.data.PluginRuntimeCall
import dev.zerotermux.plugins.data.PluginScriptRunner
import dev.zerotermux.plugins.data.PluginServiceManager
import dev.zerotermux.plugins.region.RegionContracts
import dev.zerotermux.runtime.ChrootTeardownStep
import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.runtime.RuntimePaths
import dev.zerotermux.runtime.data.ChrootLaunch
import dev.zerotermux.runtime.data.OutputBuffer
import dev.zerotermux.runtime.data.ProcessOutputDrain
import dev.zerotermux.runtime.data.TermuxSu
import dev.zerotermux.runtime.data.findSuPath
import dev.zerotermux.runtime.data.runtimePaths
import dev.zerotermux.runtime.feedStdinScript
import dev.zerotermux.terminal.data.RealSessions
import dev.zerotermux.terminal.data.newSessionDirectory
import dev.zerotermux.terminal.termuxClosesOnExit
import dev.zerotermux.terminal.termuxMaySpawnSession
import dev.zerotermux.terminal.data.SessionHost
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The [EnvironmentBackend]: every status, session, run reading and byte count comes from
 * what is actually on the device. An environment is
 * Running exactly while at least one of its session processes is alive; storage is the size of
 * its directory; memory and CPU are sampled from /proc; delete removes its files.
 *
 * Environments whose files are not (or no longer) on the device — an install that never
 * finished, files removed outside the app — stay Stopped and fail a start with the
 * environment-unsupported check, the same copy a package that declares no usable runtime gets.
 */
internal class RealEnvironmentBackend(
    private val preferences: SharedPreferences,
    private val termux: TermuxInstaller,
    private val rootfsInstaller: RootfsInstaller,
    private val imports: BackupImports,
    private val paths: RuntimePaths,
    private val sessions: SessionHost,
    private val profiles: RuntimeProfileStore,
    private val probe: RuntimeProbe,
    private val pluginRuntime: PluginRuntime,
    private val plugins: StateFlow<List<InstalledPlugin>>,
    /** Returns once the plugin store's first scan has published [plugins]. */
    private val pluginsLoaded: suspend () -> Unit,
    private val totalMemoryBytes: Long,
    /** The name a new Termux environment starts with before numbering; resolved once by the caller. */
    private val termuxBaseName: String = "Termux",
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    /** The debug switch letting chroot environments move back to PRoot or chroot-ng. */
    private val chrootCanLeave: StateFlow<Boolean> = MutableStateFlow(false),
    /**
     * Called with the environment ids a delete actually removed, once the backend's
     * snapshot already reflects it — a partial delete reports only the ids really
     * gone. The app layer drops their plugin entry records.
     */
    private val onEnvironmentsDeleted: (Set<Long>) -> Unit = {},
    /** The plugins' resident programs; this backend reports the environment facts they follow. */
    private val programs: PluginPrograms,
    /** Returns once the installed plugins have been scanned; region chains wait for it ([PluginStore.awaitLoaded]). */
    private val awaitPluginsLoaded: suspend () -> Unit = {},
    /** The language tag the person's plugin names are shown in. */
    private val localeTag: () -> String = { "en" },
) : EnvironmentBackend {

    private val filesDir = File(paths.filesDir)

    init {
        // The legacy termux_enabled flag becomes a normal record and its files-root
        // directories move under that id's directory before the records are read.
        migrateTermuxEnvironment(preferences, filesDir)
    }

    private val loadedRecords = readEnvironmentRecords(preferences)
    private val recordsFailure = (loadedRecords as? EnvironmentRecords.Unreadable)
        ?.let { EnvironmentRecordsFailure.Unreadable }
    private val records = CopyOnWriteArrayList(
        (loadedRecords as? EnvironmentRecords.Loaded)?.environments.orEmpty(),
    )
    private val terminals = CopyOnWriteArrayList<TerminalSession>()
    private var nextSessionId = FIRST_SESSION_ID
    private var nextId = maxOf(
        preferences.getLong("next_environment_id", FIRST_USER_ENVIRONMENT_ID),
        (records.maxOfOrNull { it.id } ?: (FIRST_USER_ENVIRONMENT_ID - 1L)) + 1L,
    )

    /** env id → when it first went Running in the current run; cleared when nothing lives. */
    private val runningSince = mutableMapOf<Long, Long>()
    /** env id → why its last start was refused; install failures live on the installers instead. */
    private val startFailures = mutableMapOf<Long, EnvironmentFailure?>()
    /** env id → why its last delete was refused; the record stays so the card can say why. */
    private val deleteFailures = mutableMapOf<Long, EnvironmentFailure.Delete>()
    /** env ids whose chroot start is waiting on the su request; they read Starting meanwhile. */
    private val startingIds = mutableSetOf<Long>()
    /** env ids whose chroot → PRoot/chroot-ng switch is running its su handback; they read Starting meanwhile. */
    private val runtimeSwitching = mutableSetOf<Long>()
    private val storageBytes = mutableMapOf<Long, Long>()
    private val activityState = mutableMapOf<Long, ActivitySample>()
    /** session id → the program its login shell is running, from the activity sampler's /proc pass. */
    private val runningPrograms = mutableMapOf<Long, String>()
    private val sampler = ProcSampler()
    /** Serializes the small mutable bookkeeping the collectors and UI calls touch concurrently. */
    private val lock = Any()
    /** Serializes deletes so a check-then-delete sequence can never interleave with a start. */
    private val deleteMutex = Mutex()
    /** env ids whose files are being removed; start refuses them while the delete runs. */
    private val deletingIds = mutableSetOf<Long>()
    /** env id → the live `runtime.start` supervisor; its presence means the plugin runtime is up. */
    private val pluginRunning = mutableMapOf<Long, PluginScriptRunner.PersistentScriptCall>()
    /** env id → when its plugin runtime went up, for the "running since" line. */
    private val pluginRunningSince = mutableMapOf<Long, Long>()
    /**
     * env ids whose plugin runtime reads Running without a live supervisor — adopted from a
     * `runtime.status` answer (the runtime outlived the app). The status poll keeps watching.
     */
    private val pluginAdopted = mutableSetOf<Long>()
    /** env ids with a `runtime.*` one-shot call in flight; they read Starting meanwhile. */
    private val pluginCallsInFlight = mutableSetOf<Long>()

    /**
     * The main thread and the samplers all refresh, and a sampler's snapshot can take long
     * enough (it reads /proc) that a newer one lands first; publishing it afterwards would
     * bring back what that newer refresh had just removed, such as a closed session.
     */
    private val refreshesStarted = AtomicLong()
    private var refreshPublished = 0L

    private val _snapshot = MutableStateFlow(computeSnapshot())
    override val snapshot: StateFlow<EnvironmentSnapshot> = _snapshot

    /**
     * Services contributed by plugins run while their environment reads Running; every
     * stop path below calls [PluginServiceManager.stopEnvironment] before the process
     * trees it must precede are killed.
     */
    private val serviceManager = PluginServiceManager(
        backend = pluginRuntime,
        plugins = plugins,
        environments = snapshot,
        profiles = profiles.profiles,
        scope = scope,
        pluginsLoaded = pluginsLoaded,
    )
    override val pluginServices: PluginServices get() = serviceManager

    private val pluginDirectories = OwnPluginDirectories(
        pluginsRoot = File(filesDir, PluginDirs.ROOT),
        dataRoot = File(filesDir, PluginDirs.DATA),
        versionOf = { id -> plugins.value.firstOrNull { it.id == id }?.manifest?.version },
    )

    /** Environment and session flows run through these; schema 2 hooks are their links. */
    private val regionChains = PluginRegionChains(
        plugins = plugins,
        profiles = profiles.profiles,
        hooks = PluginLifecycleHooks(pluginRuntime),
        scope = scope,
        registry = programs.registry,
        links = programs.links,
        traces = PluginHookTraces(File(filesDir, PLUGIN_HOOK_TRACES_DIR))::record,
        awaitLoaded = awaitPluginsLoaded,
        breaker = PluginHosts.regionBreaker(filesDir),
        marks = PluginHosts.callMarks,
        argRules = EnvironmentRegionRules(
            directories = pluginDirectories,
            profileKnown = { runtime, id -> profiles.profiles.value.any { it.id == id && it.runtime == runtime } },
        ).all(),
    )

    private val regionFlows = EnvironmentRegionFlows(
        chains = regionChains,
        pluginName = { id -> plugins.value.firstOrNull { it.id == id }?.manifest?.name?.resolve(localeTag()) ?: id },
        environmentOf = { id -> records.first { it.id == id } },
        profileFor = { profiles.profiles.value.profileFor(it) },
        directories = pluginDirectories,
    )

    init {
        scope.launch { termux.states.collect { fillMissingOsRelease(); fireCreatedHooks(); refresh() } }
        scope.launch { rootfsInstaller.states.collect { fillMissingOsRelease(); fireCreatedHooks(); refresh() } }
        scope.launch { imports.states.collect { fillMissingOsRelease(); fireCreatedHooks(); refresh() } }
        scope.launch { sessions.changes.collect { refresh() } }
        // Session processes live exactly as long as their session records do, for the whole
        // process — not just while a page is composed.
        scope.launch {
            snapshot.collect { sessions.retainForSessions(it.terminals, it.environments) }
        }
        scope.launch { plugins.collect { onPluginsChanged() } }
        sessions.attachPlugins(regionChains, this.programs)
        sessions.onTitleChosen = { sessionId, title ->
            terminals.find { it.id == sessionId }?.let { session ->
                terminals.removeIf { it.id == sessionId }
                terminals += session.copy(title = title)
                refresh()
            }
        }
        // Official closes a Termux session by itself when its shell ends with status 0 or 130;
        // any other ending leaves the tab with the "[Process completed ...]" line.
        sessions.onTermuxSessionEnded = { sessionId, code, signal ->
            if (termuxClosesOnExit(code, signal)) closeSession(sessionId)
        }
        scope.launch { clearTermuxTmpWhenSessionsEnd() }
        sessions.onSessionOpened = { sessionId, envId ->
            currentEnvironment(envId)?.let { env ->
                val session = terminals.firstOrNull { it.id == sessionId }
                regionChains.completed(
                    RegionContracts.SessionOpen.id,
                    env,
                    PluginSessionContext(session?.title, envId),
                )
            }
        }
        programs.start(snapshot, regionChains)
        scope.launch { storageLoop() }
        scope.launch { activityLoop() }
        scope.launch { pluginReconcile() }
        scope.launch { pluginStatusLoop() }
    }

    override suspend fun cancelInstall(id: Long) {
        val env = currentEnvironment(id) ?: return
        when {
            env.runtime == RuntimeKind.Termux -> {
                // A backup restore replaces the prefix; both jobs write the same files.
                termux.cancelAndWait(id)
                imports.cancelAndWait(id)
            }
            env.rootfs != null -> rootfsInstaller.cancelAndWait(id)
        }
    }

    override fun resumeInstalls() {
        // Repair mode leaves every install alone: resuming one is exactly what a broken
        // setup must not do, and the flag was set from the launch intent before this ran.
        if (RepairMode.requested) return
        // A killed import leaves swap residue behind; settle it before any install
        // resumes so the recovery job — not a racing bootstrap — owns the files.
        imports.resumeInterrupted()
        // A killed clone leaves its staging tree under filesDir/clone; sweep it too.
        EnvironmentClones.current?.resumeInterrupted()
        // Only an install the last process left mid-run resumes by itself, through the
        // same install() a manual retry uses; a recorded failure waits for that retry.
        records.filter { it.rootfs != null }
            .filter { rootfsInstaller.stateOf(it.id) is RootfsInstall.Interrupted }
            .forEach { install(it.id) }
        records.filter { it.runtime == RuntimeKind.Termux }
            .filter { termux.stateOf(it.id) !is TermuxInstaller.State.Failed }
            .forEach { install(it.id) }
        // A killed process leaves ruri's mounts in the mount-master namespace with
        // nothing left to run `ruri -U`; they would sit there — inflating size scans
        // and tripping every mount guard — until each environment's next stop,
        // delete or start. Foreground entry is the earliest safe sweep.
        scope.launch(Dispatchers.IO) { sweepChrootResidue() }
    }

    /**
     * Runs [runChrootTeardown] for every environment that cannot be live, so the
     * mounts and `.rurienv` a force-stop orphaned in the mount-master namespace
     * are undone once, here, instead of lingering until each environment's next
     * stop, delete or start. [runChrootTeardown] itself decides from ruri's
     * on-disk state and the su-side probe whether anything is owed — the app's
     * own /proc/mounts cannot see the mount-master namespace's mounts, so it
     * must not pre-judge here either. Each environment is re-checked against
     * the live status and busy sets right before its su calls: the maps can
     * move while earlier environments are being cleaned, and an environment
     * that just went live must keep its mounts.
     */
    private suspend fun sweepChrootResidue() {
        for (record in records) {
            val env = currentEnvironment(record.id) ?: continue
            val busy = synchronized(lock) { startingIds + deletingIds }
            if (chrootTeardownCandidates(listOf(env), busy).isEmpty()) continue
            runChrootTeardown(env)
        }
    }

    override fun install(id: Long) {
        // A clone is still writing this environment's files; installing over them
        // would interleave two writers on the same tree.
        if (EnvironmentClones.current?.cloningEnvironment(id) == true) return
        val env = currentEnvironment(id) ?: return
        when {
            env.runtime == RuntimeKind.Termux -> {
                // A backup restore owns the prefix while it runs; installing over it would clash.
                if (!imports.importing(env.id)) termux.install(id)
            }
            env.rootfs != null -> rootfsInstaller.install(env)
        }
    }

    // -- lifecycle ---------------------------------------------------------

    override suspend fun start(id: Long) = start(id, RegionCallOrigin.Person)

    override suspend fun start(id: Long, origin: RegionCallOrigin) {
        val env = currentEnvironment(id) ?: return
        if (synchronized(lock) { id in deletingIds }) return
        // A clone mid-write is not startable yet; the tap can be retried.
        if (EnvironmentClones.current?.cloningEnvironment(id) == true) return
        // An export is packing the rootfs; a start now would write into the
        // tree tar is reading. The environment stays Stopped and the tap can
        // be retried.
        if (ExportGate.exporting(id)) return
        // A backup restore owns the prefix; a start now would race its file swap.
        if (env.runtime == RuntimeKind.Termux && imports.importing(id)) return
        // A start supersedes whatever a refused delete last reported.
        synchronized(lock) { deleteFailures.remove(id) }
        if (env.runtime == RuntimeKind.Termux && !termux.installed(id)) {
            if (env.status in setOf(EnvironmentStatus.Stopped, EnvironmentStatus.Failed, EnvironmentStatus.Ready)) {
                termux.install(id)
            }
            return
        }
        // An unfinished install is not startable; install() is the only path that resumes it.
        if (env.rootfs != null && !rootfsInstaller.installed(env)) return
        if (env.status !in setOf(EnvironmentStatus.Stopped, EnvironmentStatus.Failed, EnvironmentStatus.Ready)) {
            return
        }
        if (!environmentFilesPresent(filesDir, env)) {
            failStart(id, EnvironmentFailure.RuntimeCheck(RuntimeSupport.EnvironmentUnsupported))
            return
        }
        // chroot asks for root here — the one place besides picking the runtime in the UI —
        // and the environment reads Starting while the request is in flight.
        var checkDiagnostics: SuDiagnostics? = null
        if (env.runtime == RuntimeKind.Chroot) {
            synchronized(lock) { startingIds += id }
            refresh()
            checkDiagnostics = probe.requestRoot()
        }
        val support = probe.environmentSupport(env)
        if (support != RuntimeSupport.Supported) {
            synchronized(lock) { startingIds -= id }
            failStart(
                id,
                EnvironmentFailure.RuntimeCheck(support, checkDiagnostics),
            )
            return
        }
        synchronized(lock) {
            startFailures.remove(id)
            startingIds -= id
        }
        // A chroot rootfs needs its recorded owners and special mode bits restored through su
        // once, before the first session can run with them wrong. The pass can take a while,
        // so the environment reads Starting while it runs.
        if (env.runtime == RuntimeKind.Chroot) {
            synchronized(lock) { startingIds += id }
            refresh()
            val restored = try {
                prepareChrootRootfs(env)
            } finally {
                synchronized(lock) { startingIds -= id }
            }
            if (!restored) {
                refresh()
                return
            }
        }
        val outcome = regionFlows.start(origin, env) { added ->
            SessionAdditions.set(id, added)
            val came = if (env.runtime == RuntimeKind.Plugin) startPluginRuntime(env) else startSession(env)
            if (!came) SessionAdditions.clear(id)
            came
        }
        if (outcome is EnvironmentStartOutcome.Blocked) {
            failStart(id, EnvironmentFailure.BlockedByPlugin(outcome.pluginId, outcome.pluginName, outcome.reason))
        }
    }

    /** Brings up the start session of an environment the host runs itself. */
    private suspend fun startSession(env: LinuxEnvironment): Boolean {
        val id = env.id
        val session = sessionForStart(env)
        val profile = profiles.profiles.value.profileFor(env)
        var launchFailure: SuDiagnostics? = null
        val spawned = withContext(Dispatchers.IO) {
            sessions.ensure(session, env, profile) { executable, error ->
                Log.w(TAG, "Cannot launch environment session", error)
                if (env.runtime == RuntimeKind.Chroot) {
                    launchFailure = SuDiagnostics(
                        step = SuStep.Launch,
                        kind = if (executable == null) SuFailureKind.NoExitStatus else SuFailureKind.SpawnFailed,
                        suPath = executable,
                        exitCode = null,
                        output = suOutputHead(error.toString()),
                    )
                }
            }
        }
        if (spawned) {
            regionChains.completed(RegionContracts.EnvironmentStart.id, env)
        } else {
            failStart(
                id,
                if (env.runtime == RuntimeKind.Chroot) {
                    EnvironmentFailure.RuntimeCheck(
                        RuntimeSupport.RootFailed,
                        launchFailure ?: SuDiagnostics(
                            step = SuStep.Launch,
                            kind = SuFailureKind.NoExitStatus,
                            suPath = null,
                            exitCode = null,
                            output = null,
                        ),
                    )
                } else {
                    null
                },
            )
        }
        // Running is derived from the live process; sessions.changes triggers the refresh.
        refresh()
        return spawned
    }

    override fun stop(id: Long) = stop(id, RegionCallOrigin.Person)

    override fun stop(id: Long, origin: RegionCallOrigin) {
        val env = currentEnvironment(id) ?: return
        val envSessionIds = terminals.filter { it.environmentId == id }.map { it.id }
        scope.launch(Dispatchers.IO) {
            // A plugin that carries out its own runtime's stop owns the teardown; the host's
            // bookkeeping then only re-reads what is running.
            val replaced = regionFlows.stop(origin, env) {
                programs.beforeEnvironmentStop(id)
                when (env.runtime) {
                    RuntimeKind.Plugin -> {
                        serviceManager.stopEnvironment(env)
                        stopPluginRuntime(env)
                        envSessionIds.forEach(sessions::close)
                        terminals.removeAll { it.environmentId == id }
                        synchronized(lock) { envSessionIds.forEach(runningPrograms::remove) }
                    }
                    // ruri -U kills the container's processes and unmounts before the su wrappers go.
                    RuntimeKind.Chroot -> {
                        serviceManager.stopEnvironment(env)
                        runChrootTeardown(env)
                        envSessionIds.forEach(sessions::stop)
                    }
                    else -> {
                        serviceManager.stopEnvironment(env)
                        envSessionIds.forEach(sessions::stop)
                    }
                }
                finishStop(id)
            }
            if (replaced) refresh()
        }
    }

    private fun finishStop(id: Long) {
        synchronized(lock) {
            runningSince.remove(id)
            startFailures.remove(id)
            startingIds.remove(id)
            activityState.remove(id)
            pluginRunning.remove(id)
            pluginRunningSince.remove(id)
            pluginAdopted.remove(id)
            pluginCallsInFlight.remove(id)
            terminals.filter { it.environmentId == id }.forEach { runningPrograms.remove(it.id) }
        }
        PluginSessionCommands.clear(id)
        SessionAdditions.clear(id)
        refresh()
    }

    override fun repair(id: Long) {
        val env = currentEnvironment(id) ?: return
        if (env.status != EnvironmentStatus.Failed) return
        if (env.runtime == RuntimeKind.Plugin) {
            // A plugin runtime's failure is its scripts' or its plugin's, not the rootfs
            // install's — the installer resets only when the install itself failed.
            val stale = synchronized(lock) {
                startFailures.remove(id)
                pluginAdopted.remove(id)
                pluginRunning.remove(id)
            }
            stale?.let { call ->
                scope.launch {
                    call.close()?.let { Log.w(TAG, "plugin runtime cleanup failed", it) }
                }
            }
            PluginSessionCommands.clear(id)
            if (env.rootfs != null && rootfsInstaller.stateOf(id) is RootfsInstall.Failed) {
                rootfsInstaller.reset(id)
            }
            refresh()
            return
        }
        synchronized(lock) { startFailures.remove(id) }
        when {
            env.runtime == RuntimeKind.Termux -> termux.install(id)
            env.rootfs != null -> rootfsInstaller.reset(id)
        }
        refresh()
    }

    override fun openSession(id: Long): Long? {
        val existing = terminalsOf(id).firstOrNull() ?: return newSession(id)
        touchSession(existing.id)
        return existing.id
    }

    override fun newSession(id: Long, title: String?, origin: RegionCallOrigin, fromSession: Long?): Long? {
        if (synchronized(lock) { id in deletingIds }) return null
        // Same export gate as start(): a session record on a Ready environment
        // spawns through SessionHost.transport without ever passing start().
        if (ExportGate.exporting(id)) return null
        val env = currentEnvironment(id) ?: return null
        if (env.status !in setOf(EnvironmentStatus.Running, EnvironmentStatus.Ready)) return null
        if (env.runtime == RuntimeKind.Termux && !termuxMaySpawnSession(terminalsOf(id).size)) return null
        // No session record before the chroot ownership restore: SessionHost.transport
        // spawns ruri straight from the record and never passes through start().
        if (chrootRestorePending(environmentDir(env), env.runtime)) return null
        val now = System.currentTimeMillis()
        // Official termux-app starts a new session where the current one's shell works. Only
        // a Termux session of this environment that the caller names counts as current.
        val source = fromSession?.takeIf { env.runtime == RuntimeKind.Termux && terminalsOf(id).any { s -> s.id == it } }
        val session = TerminalSession(
            id = nextSessionId(),
            environmentId = id,
            number = (terminals.filter { it.environmentId == id }.maxOfOrNull { it.number } ?: 0) + 1,
            directory = "~",
            lastCommand = null,
            lastActiveAt = now,
            title = title,
            workingDirectory = newSessionDirectory(source) { sessions.startDirectoryFrom(it) },
        )
        terminals += session
        markUsed(id, now)
        refresh()
        // The person's and the remote page's sessions go through the chain when they attach
        // (SessionHost.open); a second call here would run every link twice for one session.
        if (origin != RegionCallOrigin.Person && origin != RegionCallOrigin.Remote) {
            scope.launch { observeSessionOpen(env, session, origin) }
        }
        return session.id
    }

    /**
     * Runs `session.open@1` for a session the AI, an MCP client or a plugin opened: only the
     * translated schema 2 links take part, and the call is traced. The arguments cannot change
     * what opened, since the session process starts from its record when it attaches.
     */
    private suspend fun observeSessionOpen(env: LinuxEnvironment, session: TerminalSession, origin: RegionCallOrigin) {
        val os = env.osRelease ?: OsReleaseInfo.EMPTY
        val args = JSONObject()
            .put(
                "environment",
                JSONObject().put("id", env.id).put("name", env.customName ?: env.distribution.name)
                    .put(
                        "os",
                        JSONObject().put("id", os.id).put("idLike", JSONArray(os.idLike))
                            .apply { os.versionId?.let { put("versionId", it) } },
                    )
                    .put("runtime", env.runtime.scriptWireName)
                    .put("root", scriptRunsAsRoot(env.runtime, profiles.profiles.value.profileFor(env))),
            )
            .put("command", JSONArray())
            .put("variables", JSONObject())
            .apply { session.title?.let { put("title", it) } }
        regionChains.call(
            RegionCall(RegionContracts.SessionOpen.id, env, origin, args, session.id, PluginSessionContext(session.title, env.id)),
        ) {
            JSONObject().put(
                "session",
                JSONObject().put("id", session.id).put("environmentId", env.id).apply { session.title?.let { put("title", it) } },
            )
        }
    }

    /**
     * Official clears `$PREFIX/tmp` when its service goes away, which is when the last session
     * is gone; here that is each Termux environment losing its last session record, so one
     * environment's cleanup never touches another's files.
     */
    private suspend fun clearTermuxTmpWhenSessionsEnd() {
        var active = emptySet<Long>()
        snapshot.collect { state ->
            val termuxIds = state.environments.filter { it.runtime == RuntimeKind.Termux }.map { it.id }.toSet()
            val now = state.terminals.map { it.environmentId }.filter { it in termuxIds }.toSet()
            val idle = active - now
            active = now
            if (idle.isNotEmpty()) {
                withContext(Dispatchers.IO) { idle.forEach { clearTermuxTmpDir(filesDir, it) } }
            }
        }
    }

    override fun closeSession(sessionId: Long) {
        sessions.close(sessionId)
        terminals.removeAll { it.id == sessionId }
        synchronized(lock) { runningPrograms.remove(sessionId) }
        refresh()
    }

    override fun touchSession(sessionId: Long) {
        val session = terminals.find { it.id == sessionId } ?: return
        val now = System.currentTimeMillis()
        // A session whose process already exited carries its status into the record
        // once, so the tab can show it after the process is gone.
        val ended = sessions.exitCode(sessionId)
        val update = if (ended != null && session.exitCode == null) session.copy(exitCode = ended) else session
        terminals.removeIf { it.id == sessionId }
        terminals += update.copy(lastActiveAt = now)
        markUsed(session.environmentId, now)
        refresh()
    }

    /**
     * The program [sessionId]'s login shell is running right now, read fresh from /proc
     * rather than the sampler's last published value — the close path asks this so a task
     * started moments ago is not missed between samples. Null at an idle prompt, without
     * a live process, or when /proc cannot be read.
     */
    override suspend fun sessionRunningProgram(sessionId: Long): String? =
        withContext(Dispatchers.IO) {
            val rootPid = sessions.pids()[sessionId] ?: return@withContext null
            sessionRunningProgram(rootPid = rootPid, table = sampler.processTable())
        }

    // -- records -----------------------------------------------------------

    override fun createEnvironment(
        distribution: Distribution,
        name: String,
        runtime: RuntimeKind,
        declaredRuntimes: Set<RuntimeKind>?,
        profileId: String?,
        rootfs: RootfsSource?,
        pluginRuntime: PluginRuntimeRef?,
    ): Long {
        val id = nextEnvironmentId()
        val environment = newEnvironmentRecord(id, distribution).copy(
            customName = normalizedName(name),
            runtime = runtime,
            declaredRuntimes = declaredRuntimes,
            profileId = profileId,
            rootfs = rootfs,
            pluginRuntime = pluginRuntime,
            // Termux's identity is fixed; a rootfs environment's is read when its files land.
            osRelease = if (runtime == RuntimeKind.Termux) OsReleaseInfo.TERMUX else null,
        )
        records += environment
        persist()
        if (rootfs != null) rootfsInstaller.install(environment)
        refresh()
        return id
    }

    override suspend fun createEnvironment(
        origin: RegionCallOrigin,
        request: EnvironmentCreateRequest,
    ): EnvironmentCreation {
        // The record does not exist yet; links see the one it will get, without taking its id.
        val prospective = newEnvironmentRecord(synchronized(lock) { nextId }, request.distribution).copy(
            customName = normalizedName(request.name),
            runtime = request.runtime,
            declaredRuntimes = request.declaredRuntimes,
            profileId = request.profileId,
            rootfs = request.rootfs,
            pluginRuntime = request.pluginRuntime,
            osRelease = if (request.runtime == RuntimeKind.Termux) OsReleaseInfo.TERMUX else null,
        )
        return regionFlows.create(origin, prospective, request) { settled ->
            createEnvironment(
                settled.distribution, settled.name, settled.runtime, settled.declaredRuntimes,
                settled.profileId, settled.rootfs, settled.pluginRuntime,
            )
        }
    }

    override fun cloneEnvironment(source: LinuxEnvironment, name: String): Long? {
        val record = records.find { it.id == source.id } ?: return null
        val id = nextEnvironmentId()
        records += newEnvironmentRecord(id, record.distribution).copy(
            customName = normalizedName(name),
            runtime = record.runtime,
            declaredRuntimes = record.declaredRuntimes,
            profileId = record.profileId,
            rootfs = record.rootfs,
            pluginRuntime = record.pluginRuntime,
            osRelease = record.osRelease,
        )
        persist()
        refresh()
        return id
    }

    override fun addTermuxEnvironment(): Long {
        // Every call adds another Termux environment, numbered like any duplicate name;
        // the install itself is idempotent per environment, so it runs right away.
        val id = createEnvironment(
            Distribution.Termux, uniqueTermuxName(records, termuxBaseName),
            RuntimeKind.Termux, null, null, null, null,
        )
        termux.install(id)
        return id
    }

    override fun rename(id: Long, name: String) {
        val normalized = normalizedName(name) ?: return
        updateRecord(id) { it.copy(customName = normalized) }
    }

    override fun clearName(id: Long) {
        updateRecord(id) { it.copy(customName = null) }
    }

    override fun setRuntime(id: Long, runtime: RuntimeKind): Boolean {
        val env = records.find { it.id == id } ?: return false
        if (!runtime.rootfs || !env.runtime.rootfs || env.runtime == runtime) return false
        // chroot moves back to the unprivileged runtimes only while the debug switch is
        // on; its files are handed back to the app through su before the record may change.
        if (runtime !in env.runtime.switchableRuntimes(chrootCanLeave.value)) return false
        if (synchronized(lock) { id in runtimeSwitching }) return false
        val status = currentEnvironment(id)?.status
        if (status == null || status == EnvironmentStatus.Starting) return false
        if (env.runtime == RuntimeKind.Chroot) {
            // A delete in flight owns the files; handing them back underneath it helps nobody.
            if (synchronized(lock) { id in deletingIds }) return false
            // Leaving chroot is the one switch that must finish its su handback before
            // the record may change; it runs detached and reports like a failed start.
            beginChrootHandback(id, runtime)
            return true
        }
        // A running environment stops first — its sessions end before the runtime
        // changes — while an idle one's stay open and launch under the new runtime.
        if (status == EnvironmentStatus.Running) stop(id)
        // A failure recorded against the old runtime does not follow the switch.
        synchronized(lock) { startFailures.remove(id) }
        // A profile belongs to one runtime, so a new runtime starts from its default profile.
        updateRecord(id) { it.copy(runtime = runtime, profileId = null, pluginRuntime = null) }
        return true
    }

    override fun setProfile(id: Long, profileId: String?) {
        updateRecord(id) { it.copy(profileId = profileId) }
    }

    override fun forgetProfile(profileId: String) {
        records.filter { it.profileId == profileId }.forEach { setProfile(it.id, null) }
    }

    // -- login shell ---------------------------------------------------------

    override suspend fun availableShells(id: Long): List<String>? {
        val env = currentEnvironment(id) ?: return null
        return environmentAvailableShells(filesDir, env, profiles.profiles.value.profileFor(env))
    }

    override suspend fun loginShell(id: Long): String? {
        val env = currentEnvironment(id) ?: return null
        return environmentLoginShell(filesDir, env, profiles.profiles.value.profileFor(env))
    }

    override suspend fun setLoginShell(id: Long, shell: String): Boolean {
        val env = currentEnvironment(id) ?: return false
        return environmentSetLoginShell(
            filesDir, suPaths(), env, profiles.profiles.value.profileFor(env), shell,
        )
    }

    override suspend fun delete(id: Long): Boolean = deleteAll(setOf(id))

    override suspend fun deleteAll(ids: Set<Long>): Boolean {
        val eligible = records.filter { it.id in ids && it.canDelete }
        if (ids.isEmpty() || eligible.size != ids.size) return false
        // A clone touching any of these — as source or as the new environment — stops
        // first; its own cleanup removes the partial tree through delete() below.
        ids.forEach { EnvironmentClones.current?.cancelClone(it) }
        return deleteMutex.withLock {
            synchronized(lock) { deletingIds += ids }
            sessions.blockEnvironments(ids)
            var deleted = false
            var gone = emptySet<Long>()
            try {
                val result = deleteEligible(eligible, ids)
                deleted = result.first
                gone = result.second
            } finally {
                sessions.unblockEnvironments(ids)
                synchronized(lock) { deletingIds -= ids }
                refresh()
            }
            if (gone.isNotEmpty()) onEnvironmentsDeleted(gone)
            deleted
        }
    }

    private suspend fun deleteEligible(
        eligible: List<LinuxEnvironment>,
        ids: Set<Long>,
    ): Pair<Boolean, Set<Long>> {
        // Sessions end and their processes are reaped before any file is touched; a live
        // process could keep writing into the tree while it is removed. Any rootfs still
        // carrying ruri state needs its teardown verified clean before rm may run —
        // the check keys on what ruri left, so it applies whatever runtime is recorded now.
        val failures = mutableMapOf<Long, EnvironmentFailure.Delete>()
        for (env in eligible) {
            // Services get service.stop while the environment can still host scripts,
            // before ruri -U, the session kills and the file removal that follows.
            serviceManager.stopEnvironment(env)
            if (env.runtime == RuntimeKind.Plugin) stopPluginRuntimeForDelete(env)
            val sessionIds = terminals.filter { it.environmentId == env.id }.map { it.id }
            prepareEnvironmentDelete(
                sessionIds = sessionIds,
                closeSession = { sessions.closeAndWait(it) },
                teardown = { runChrootTeardown(env) },
            )?.let {
                failures[env.id] = it
                continue
            }
        }
        // The session records go before the files so nothing can re-attach a process mid-delete.
        val removedSessions = terminals.filter { it.environmentId in ids - failures.keys }
        terminals.removeAll { it.environmentId in ids - failures.keys }
        synchronized(lock) { removedSessions.forEach { runningPrograms.remove(it.id) } }
        // Stop installs still writing into these directories and wait for them to drain;
        // the cancelled jobs keep their partial files, which the delete then removes.
        for (env in eligible) {
            if (env.id in failures) continue
            when {
                env.runtime == RuntimeKind.Termux -> {
                    termux.cancelAndWait(env.id)
                    imports.cancelAndWait(env.id)
                }
                env.rootfs != null -> rootfsInstaller.cancelAndWait(env.id)
            }
        }
        val envById = eligible.associateBy { it.id }
        val gone = mutableSetOf<Long>()
        // Files go first: the records drop only when every directory is really gone, so a
        // failed delete leaves the environment listed and retryable instead of orphaned.
        withContext(Dispatchers.IO) {
            for (id in ids) {
                if (id in failures) continue
                val failure = deleteEnvironmentDir(envById.getValue(id))
                if (failure != null) failures[id] = failure else gone += id
            }
        }
        synchronized(lock) {
            ids.forEach(deleteFailures::remove)
            failures.forEach { (id, failure) -> deleteFailures[id] = failure }
        }
        refresh()
        // Records drop only for directories really gone; a failed one stays listed with its
        // reason, and a succeeded one in a mixed batch does not linger as a ghost either.
        if (gone.isNotEmpty()) {
            records.removeAll { it.id in gone }
            synchronized(lock) {
                gone.forEach { id ->
                    runningSince.remove(id)
                    startFailures.remove(id)
                    startingIds.remove(id)
                    activityState.remove(id)
                    storageBytes.remove(id)
                    pluginRunning.remove(id)
                    pluginRunningSince.remove(id)
                    pluginAdopted.remove(id)
                    pluginCallsInFlight.remove(id)
                }
            }
            gone.forEach(PluginSessionCommands::clear)
            gone.forEach(rootfsInstaller::reset)
            persist()
        }
        return failures.isEmpty() to gone
    }

    /**
     * Removes one environment's directory, answering why it could not when it cannot. A
     * chroot environment — or one that ran the ownership restore before switching runtimes,
     * or a Termux environment root entered through `su` — can hold root-owned files the app
     * cannot remove, so those go through su's `rm -rf`;
     * everything else uses the shared link-safe delete, which restores owner bits on the
     * way down so read-only distro directories do not block it. The su delete's own guard
     * proves in the mount-master namespace that nothing is mounted under the whole
     * directory — not only under rootfs/, since the delete removes all of it and rm -rf
     * through a leftover bind mount deletes the mounted filesystem's contents; the app's
     * /proc/mounts cannot see that namespace's mounts (KernelSU), so the verdict cannot
     * come from here. A separate guard probe runs first only to report Mounts rather than
     * Files when it is the mounts that blocked the delete — the spec's guard still
     * re-checks inside the same su command before rm runs. An already-gone directory
     * counts as deleted so a retry after a partial batch converges. Null means the
     * directory is gone.
     */
    private suspend fun deleteEnvironmentDir(
        env: LinuxEnvironment,
    ): EnvironmentFailure.Delete? {
        val dir = environmentDir(env)
        if (!dir.exists()) return null
        val mayHoldRootFiles = env.runtime == RuntimeKind.Chroot ||
            File(dir, ChrootOwnership.RESTORED_NAME).exists() ||
            File(dir, TermuxSu.ROOT_USED_NAME).exists()
        if (!mayHoldRootFiles) {
            markDeleting(env, dir)
            return if (deleteTree(dir.toPath())) null else EnvironmentFailure.Delete.Files
        }
        val freshPaths = suPaths()
        val spec = ChrootOwnership.deleteSpec(freshPaths, dir.absolutePath)
            ?: return EnvironmentFailure.Delete.Files
        val mountsClear = ChrootLaunch.unmountedSpec(freshPaths, dir.absolutePath, "exit 0")
        if (!runLaunchSpec(mountsClear, DELETE_TIMEOUT_MS).ok) {
            return EnvironmentFailure.Delete.Mounts
        }
        markDeleting(env, dir)
        return when {
            !runLaunchSpec(spec, DELETE_TIMEOUT_MS).ok -> EnvironmentFailure.Delete.Files
            dir.exists() -> EnvironmentFailure.Delete.Files
            else -> null
        }
    }

    /**
     * Drops the ready marker and renames the environment's payload directory — `rootfs`
     * for rootfs environments, `usr` for Termux — to its `.deleting` name before any file
     * is removed, so a delete killed or failed mid-way never leaves a half-deleted tree
     * that reads as installed or gets picked up as "unpacked, awaiting setup" on restart.
     */
    private fun markDeleting(env: LinuxEnvironment, dir: File) {
        rootfsReadyMarker(filesDir, env.id).delete()
        val (live, deleting) = when (env.runtime) {
            RuntimeKind.Termux -> File(dir, "usr") to termuxDeletingDir(filesDir, env.id)
            else -> File(dir, "rootfs") to File(dir, DELETING_ROOTFS_NAME)
        }
        if (live.exists() && !deleting.exists()) {
            live.renameTo(deleting)
        }
    }

    /**
     * The one-time ownership restore a chroot rootfs needs before it first runs: the unpack
     * records only the entries whose tar owner or special mode bits differ from plain
     * root:root rwx, and this pass rewrites the whole tree through su — a bulk chown plus
     * the recorded exceptions. The marker in the environment directory makes it run once;
     * a failed pass leaves no marker, so the next start retries.
     */
    private suspend fun prepareChrootRootfs(env: LinuxEnvironment): Boolean {
        val dir = environmentDir(env)
        if (File(dir, ChrootOwnership.RESTORED_NAME).isFile) return true
        // A crashed earlier session can leave mounts under the rootfs; the ownership pass
        // chowns everything it walks, so leftovers are undone first — and the restore
        // spec's own guard re-proves the mount table inside su, in the namespace the
        // mounts live in, before the chown runs. The app's /proc/mounts cannot see
        // that namespace's mounts, so no verdict is taken here.
        runChrootTeardown(env)
        val rootfsDir = environmentRootfsDir(filesDir, env)
        val manifest = File(dir, ChrootOwnership.MANIFEST_NAME)
        val entries = try {
            withContext(Dispatchers.IO) {
                if (manifest.isFile) ChrootOwnership.manifestEntries(manifest.readText()) else emptyList()
            }
        } catch (e: Exception) {
            Log.w(TAG, "ownership manifest for environment ${env.id} could not be read", e)
            failStart(env.id, EnvironmentFailure.Storage)
            return false
        }
        val spec = ChrootOwnership.restoreSpec(
            suPaths(),
            File(dir, ChrootOwnership.SCRIPT_NAME).absolutePath,
            rootfsDir.absolutePath,
        )
        if (spec == null) {
            failStart(env.id, EnvironmentFailure.RuntimeCheck(
                RuntimeSupport.RootFailed, ownershipDiagnostics(null),
            ))
            return false
        }
        val failure = withContext(Dispatchers.IO) {
            try {
                dir.mkdirs()
                // The script runs as root on the host; entries that no longer name a
                // plain file inside the rootfs — a session can have replaced one with an
                // absolute link — are dropped here rather than followed there.
                val plan = ChrootOwnership.planRestore(rootfsDir, entries)
                plan.dropped.forEach {
                    Log.w(TAG, "ownership restore skips '${it.path}': not a plain file inside the rootfs")
                }
                // The same su pass also turns every link2symlink group back into real hard
                // links — the only place link(2) is permitted under /data is as root.
                File(dir, ChrootOwnership.SCRIPT_NAME)
                    .writeText(plan.script + ChrootHardlinks.plan(rootfsDir))
            } catch (e: Exception) {
                Log.w(TAG, "ownership restore script for environment ${env.id} could not be written", e)
                return@withContext EnvironmentFailure.Storage
            }
            val outcome = runLaunchSpec(spec, RESTORE_TIMEOUT_MS)
            if (!outcome.ok) {
                return@withContext EnvironmentFailure.RuntimeCheck(
                    RuntimeSupport.RootFailed, ownershipDiagnostics(outcome),
                )
            }
            try {
                File(dir, ChrootOwnership.RESTORED_NAME).writeText("")
            } catch (e: Exception) {
                Log.w(TAG, "ownership restore marker for environment ${env.id} could not be written", e)
                return@withContext EnvironmentFailure.Storage
            }
            null
        }
        if (failure != null) {
            failStart(env.id, failure)
            return false
        }
        return true
    }

    /**
     * The chroot → PRoot/chroot-ng switch [setRuntime] accepted: it runs detached on
     * [scope] while the environment reads Starting, and only a completed su handback
     * lets the record change. Any failure keeps the chroot record and reports on the
     * environment like a failed start.
     */
    private fun beginChrootHandback(id: Long, target: RuntimeKind) {
        synchronized(lock) { runtimeSwitching += id }
        // No transport may spawn into the tree while su rewrites its owners — the same
        // block delete puts on the environment for the same reason.
        sessions.blockEnvironments(setOf(id))
        refresh()
        scope.launch {
            val failure = try {
                handbackChroot(id, target)
            } finally {
                sessions.unblockEnvironments(setOf(id))
                synchronized(lock) { runtimeSwitching -= id }
                refresh()
            }
            failure?.let { failStart(id, it) }
        }
    }

    /**
     * One chroot → PRoot/chroot-ng switch: plugin services end, every session process
     * is reaped, ruri's teardown proves the mounts are gone, the restore marker drops
     * so the next chroot start redoes the ownership pass, and only then does the su
     * handback rewrite the tree and the record follow. Null on success; any refusal
     * comes back as the failure the environment reports, with the record still chroot.
     */
    private suspend fun handbackChroot(id: Long, target: RuntimeKind): EnvironmentFailure? {
        val env = records.find { it.id == id } ?: return null
        // The record moved on — deleted, or already off chroot — before the handback ran.
        if (env.runtime != RuntimeKind.Chroot || synchronized(lock) { id in deletingIds }) {
            return null
        }
        val dir = environmentDir(env)
        val rootfsDir = environmentRootfsDir(filesDir, env)
        // Services get service.stop while the environment can still host scripts,
        // before ruri -U and the session kills that follow — the same order delete uses.
        serviceManager.stopEnvironment(env)
        // ruri -U kills the container's processes and unmounts; the mounts check must
        // come back empty before chown walks the tree — the same teardown delete runs.
        if (!runChrootTeardown(env)) {
            return EnvironmentFailure.RuntimeCheck(
                RuntimeSupport.RootFailed, ownershipDiagnostics(null),
            )
        }
        val sessionIds = terminals.filter { it.environmentId == id }.map { it.id }
        for (sessionId in sessionIds) {
            if (!sessions.closeAndWait(sessionId)) {
                return EnvironmentFailure.RuntimeCheck(
                    RuntimeSupport.RootFailed,
                    SuDiagnostics(
                        step = SuStep.Ownership,
                        kind = SuFailureKind.NoExitStatus,
                        suPath = null,
                        exitCode = null,
                        output = suOutputHead("session processes did not exit"),
                    ),
                )
            }
        }
        finishStop(id)
        // The marker goes before the script: a tree the script already touched must get
        // its recorded owners back on the next chroot start, not be trusted half-handed.
        val marker = File(dir, ChrootOwnership.RESTORED_NAME)
        if (marker.exists() && !marker.delete()) {
            Log.w(TAG, "ownership marker for environment $id could not be deleted")
            return EnvironmentFailure.Storage
        }
        val failure = withContext(Dispatchers.IO) { runHandbackScript(dir, rootfsDir) }
        if (failure != null) return failure
        updateRecord(id) { it.copy(runtime = target, profileId = null, pluginRuntime = null) }
        return null
    }

    /**
     * Writes [ChrootHandback.script] into the environment directory and runs it through
     * su under the mount guard; a failed run reports the outcome's diagnostics. The
     * script may already have chowned part of the tree — the caller dropped the restore
     * marker, so the next chroot start redoes the ownership pass.
     */
    private suspend fun runHandbackScript(dir: File, rootfsDir: File): EnvironmentFailure? {
        val script = File(dir, ChrootHandback.SCRIPT_NAME)
        try {
            dir.mkdirs()
            script.writeText(
                ChrootHandback.script(rootfsDir.path, Os.getuid(), Os.getgid()),
            )
        } catch (e: Exception) {
            Log.w(TAG, "ownership handback script could not be written", e)
            return EnvironmentFailure.Storage
        }
        val spec = ChrootHandback.handbackSpec(
            suPaths(), script.absolutePath, rootfsDir.path,
        ) ?: return EnvironmentFailure.RuntimeCheck(
            RuntimeSupport.RootFailed, ownershipDiagnostics(null),
        )
        val outcome = runLaunchSpec(spec, HANDBACK_TIMEOUT_MS)
        return if (outcome.ok) {
            null
        } else {
            EnvironmentFailure.RuntimeCheck(
                RuntimeSupport.RootFailed, ownershipDiagnostics(outcome),
            )
        }
    }

    // -- internals ---------------------------------------------------------

    private fun currentEnvironment(id: Long): LinuxEnvironment? =
        _snapshot.value.environments.find { it.id == id }

    private fun terminalsOf(id: Long) = terminals.filter { it.environmentId == id }
        .sortedByDescending { it.lastActiveAt }

    private fun updateRecord(id: Long, change: (LinuxEnvironment) -> LinuxEnvironment) {
        val index = records.indexOfFirst { it.id == id }
        if (index < 0) return
        records[index] = change(records[index])
        persist()
        refresh()
    }

    private fun markUsed(id: Long, now: Long) {
        updateRecord(id) { it.copy(lastUsedAt = now) }
    }

    private fun persist() = persistEnvironmentRecords(preferences, records, nextId, recordsFailure)

    /**
     * One-time fill of [LinuxEnvironment.osRelease] for records saved before the field
     * existed: Termux is fixed, a rootfs environment is read once its files are on disk.
     * Records that already carry a value are skipped, so this runs as a migration, not a
     * fallback — after it, nothing reads os-release again.
     */
    private fun fillMissingOsRelease() {
        records.filter { it.osRelease == null }.forEach { env ->
            val os = environmentOsRelease(filesDir, env) ?: return@forEach
            updateRecord(env.id) { it.copy(osRelease = os) }
        }
    }

    private fun fireCreatedHooks() {
        records.forEach { env ->
            if (!environmentFilesPresent(filesDir, env)) return@forEach
            val marker = File(environmentDir(env), CREATED_HOOK_MARKER)
            if (marker.isFile) return@forEach
            if (writeStateMarker(environmentDir(env), CREATED_HOOK_MARKER)) {
                regionChains.completed(RegionContracts.EnvironmentCreate.id, env)
            }
        }
    }

    private fun failStart(id: Long, failure: EnvironmentFailure?) {
        synchronized(lock) { startFailures[id] = failure }
        refresh()
    }

    private fun nextEnvironmentId(): Long = synchronized(lock) { nextId++ }

    private fun nextSessionId(): Long = synchronized(lock) { nextSessionId++ }

    /** The session a start reuses: the most recently active one of the environment, or a new one. */
    private fun sessionForStart(env: LinuxEnvironment): TerminalSession {
        val now = System.currentTimeMillis()
        terminalsOf(env.id).firstOrNull()?.let { existing ->
            val restarting = existing.copy(lastActiveAt = now, exitCode = null)
            terminals.removeIf { it.id == existing.id }
            terminals += restarting
            markUsed(env.id, now)
            return restarting
        }
        val session = TerminalSession(
            id = nextSessionId(),
            environmentId = env.id,
            number = (terminals.filter { it.environmentId == env.id }.maxOfOrNull { it.number } ?: 0) + 1,
            directory = "~",
            lastCommand = null,
            lastActiveAt = now,
        )
        terminals += session
        markUsed(env.id, now)
        return session
    }

    // -- snapshot ----------------------------------------------------------

    private fun computeSnapshot(): EnvironmentSnapshot {
        val now = System.currentTimeMillis()
        val running = synchronized(lock) { runningPrograms.toMap() }
        // The sampler's answers overlay the records; with none published the records
        // already read idle and no copies are needed.
        val sessionRecords = if (running.isEmpty()) {
            terminals.toList()
        } else {
            terminals.map { it.copy(runningProgram = running[it.id]) }
        }
        return EnvironmentSnapshot(
            buildEnvironments(now),
            sessionRecords,
            recordsFailure = recordsFailure,
        )
    }

    private fun refresh() {
        val refresh = refreshesStarted.incrementAndGet()
        val next = computeSnapshot()
        synchronized(refreshesStarted) {
            if (refresh < refreshPublished) return
            refreshPublished = refresh
            _snapshot.value = next
        }
    }

    private fun buildEnvironments(now: Long): List<LinuxEnvironment> {
        val livePids = sessions.pids()
        val liveEnvIds = terminals.filter { it.id in livePids.keys }.map { it.environmentId }.toSet()
        synchronized(lock) {
            liveEnvIds.forEach { runningSince.putIfAbsent(it, now) }
            (runningSince.keys - liveEnvIds).forEach { runningSince.remove(it) }
            activityState.keys.filterNot(liveEnvIds::contains).forEach(activityState::remove)
        }
        return records.map { derive(it, liveEnvIds) }
    }

    private fun derive(env: LinuxEnvironment, liveEnvIds: Set<Long>): LinuxEnvironment {
        if (env.runtime == RuntimeKind.Plugin) return derivePlugin(env, liveEnvIds)
        val running = env.id in liveEnvIds
        val install = installState(env)
        val (installStatus, installFailure) = if (running) {
            EnvironmentStatus.Running to null
        } else {
            idleStatus(env, install)
        }
        val startFailure = synchronized(lock) { startFailures[env.id] }
        val starting = synchronized(lock) {
            env.id in startingIds || env.id in runtimeSwitching
        }
        val (status, failure) = when {
            running -> EnvironmentStatus.Running to null
            starting || installStatus == EnvironmentStatus.Starting -> EnvironmentStatus.Starting to null
            installStatus == EnvironmentStatus.Failed -> EnvironmentStatus.Failed to installFailure
            startFailures.containsKey(env.id) ->
                EnvironmentStatus.Failed to synchronized(lock) { startFailures[env.id] }
            synchronized(lock) { deleteFailures[env.id] } != null ->
                EnvironmentStatus.Failed to synchronized(lock) { deleteFailures[env.id] }
            else -> installStatus to null
        }
        val activity = if (running) synchronized(lock) { activityState[env.id] }?.toActivity(totalMemoryBytes) else null
        return env.copy(
            storageBytes = synchronized(lock) { storageBytes[env.id] },
            status = status,
            failure = failure,
            startedAt = if (running) synchronized(lock) { runningSince[env.id] } else null,
            install = install,
            activity = activity,
        )
    }

    /**
     * The file install the card reads for [env]: a Termux environment's bootstrap install —
     * or the backup restore that owns its prefix while one runs — and a rootfs
     * environment's catalog install. Environments with neither have no file install.
     */
    private fun installState(env: LinuxEnvironment): RootfsInstall? = when {
        env.runtime == RuntimeKind.Termux -> {
            // A backup restore owns the prefix while it runs; the card reads it like an install.
            when (val import = imports.stateOf(env.id)) {
                is RootfsInstall.Installing, is RootfsInstall.Failed -> import
                else -> termux.stateOf(env.id).toRootfsInstall()
            }
        }
        env.rootfs != null -> rootfsInstaller.stateOf(env.id)
        else -> null
    }

    /** Status from the install state when no process is alive; files decide Stopped vs Ready. */
    private fun idleStatus(
        env: LinuxEnvironment,
        install: RootfsInstall?,
    ): Pair<EnvironmentStatus, EnvironmentFailure?> {
        if (install == null) return EnvironmentStatus.Stopped to null
        val onDisk = when {
            env.runtime == RuntimeKind.Termux -> termux.installed(env.id)
            env.rootfs != null -> rootfsInstaller.installed(env)
            else -> false
        }
        return install.cardStatus(onDisk, installedStatus(env))
    }

    /**
     * Opening a Ready environment may spawn its first shell through SessionHost.transport.
     * Restarting a retained tab or restoring chroot ownership must go through Start.
     */
    private fun installedStatus(env: LinuxEnvironment): Pair<EnvironmentStatus, EnvironmentFailure?> =
        if (chrootRestorePending(environmentDir(env), env.runtime) ||
            terminals.any { it.environmentId == env.id && sessions.isStopped(it.id) }
        ) {
            EnvironmentStatus.Stopped to null
        } else {
            EnvironmentStatus.Ready to null
        }

    // -- plugin runtimes ---------------------------------------------------

    /**
     * The plugin and contribution an environment's [PluginRuntimeRef] names, or null when the
     * plugin is gone, disabled, or no longer declares that runtime. Records outlive plugins:
     * the environment stays listed and reports the missing runtime instead of disappearing.
     */
    private fun pluginRuntimeFor(ref: PluginRuntimeRef?): Pair<InstalledPlugin, RuntimeContribution>? {
        if (ref == null) return null
        val plugin = plugins.value.firstOrNull { it.id == ref.pluginId && it.enabled } ?: return null
        val contribution = plugin.manifest.contributions.runtimes
            .firstOrNull { it.id == ref.runtimeId } ?: return null
        return plugin to contribution
    }

    /**
     * Start for a plugin-runtime environment: `runtime.create` once after the rootfs lands,
     * then `runtime.start` as a persistent call — the script answers and keeps running as
     * the runtime's supervisor, so the environment reads Running until that process exits.
     */
    private fun startPluginRuntime(env: LinuxEnvironment): Boolean {
        // Repair mode runs no plugin code; the environment simply stays stopped.
        if (RepairMode.requested) return false
        val resolved = pluginRuntimeFor(env.pluginRuntime)
        if (resolved == null) {
            failStart(env.id, EnvironmentFailure.PluginUnavailable)
            return false
        }
        val (plugin, contribution) = resolved
        scope.launch {
            synchronized(lock) { pluginCallsInFlight += env.id }
            refresh()
            try {
                if (!pluginRuntimeCreated(env)) {
                    when (
                        val created = pluginRuntime.call(
                            plugin, env, null, PluginKind.RuntimeCreate, contribution.create,
                            timeoutMs = RUNTIME_CALL_TIMEOUT_MS,
                        )
                    ) {
                        PluginCallResult.Unsupported -> {
                            failStart(env.id, EnvironmentFailure.RuntimeCheck(RuntimeSupport.EnvironmentUnsupported))
                            return@launch
                        }
                        is PluginCallResult.Failed -> {
                            failStart(env.id, EnvironmentFailure.PluginScript(created.message))
                            return@launch
                        }
                        is PluginCallResult.Responded -> {
                            if (!created.response.ok) {
                                failStart(
                                    env.id,
                                    EnvironmentFailure.PluginScript(
                                        created.response.error ?: created.response.message,
                                    ),
                                )
                                return@launch
                            }
                            if (!markPluginRuntimeCreated(env)) {
                                // Without the marker the next start would rerun create,
                                // so this start fails honestly instead of risking that.
                                failStart(env.id, EnvironmentFailure.Storage)
                                return@launch
                            }
                        }
                    }
                }
                when (
                    val started = pluginRuntime.callPersistent(
                        plugin, env, PluginKind.RuntimeStart, contribution.start,
                        responseTimeoutMs = RUNTIME_START_RESPONSE_TIMEOUT_MS,
                    )
                ) {
                    PluginRuntimeCall.Unsupported -> {
                        failStart(env.id, EnvironmentFailure.RuntimeCheck(RuntimeSupport.EnvironmentUnsupported))
                    }
                    is PluginRuntimeCall.Failed -> {
                        failStart(env.id, EnvironmentFailure.PluginScript(started.message))
                    }
                    is PluginRuntimeCall.Ready -> {
                        val response = started.response
                        if (!response.ok) {
                            started.call.close()?.let {
                                Log.w(TAG, "plugin runtime cleanup failed", it)
                            }
                            failStart(
                                env.id,
                                EnvironmentFailure.PluginScript(response.error ?: response.message),
                            )
                            return@launch
                        }
                        synchronized(lock) {
                            pluginRunning[env.id] = started.call
                            pluginRunningSince[env.id] = System.currentTimeMillis()
                            pluginAdopted -= env.id
                            startFailures.remove(env.id)
                        }
                        PluginSessionCommands.set(env.id, response.command)
                        scope.launch {
                            started.call.awaitExit()
                            onPluginRuntimeExit(env.id, started.call)
                        }
                        regionChains.completed(RegionContracts.EnvironmentStart.id, env)
                        refresh()
                    }
                }
            } finally {
                synchronized(lock) { pluginCallsInFlight -= env.id }
                refresh()
            }
        }
        return true
    }

    /**
     * Stop for a plugin-runtime environment: the `runtime.stop` script gets its chance at a
     * graceful shutdown while the supervisor still holds the runtime up, then the supervisor
     * tree is killed and its bookkeeping cleared.
     */
    private suspend fun stopPluginRuntime(env: LinuxEnvironment) {
        pluginRuntimeFor(env.pluginRuntime)?.let { (plugin, contribution) ->
            pluginRuntime.call(
                plugin, env, null, PluginKind.RuntimeStop, contribution.stop,
                timeoutMs = RUNTIME_CALL_TIMEOUT_MS,
            )
        }
        val call = synchronized(lock) { pluginRunning.remove(env.id) }
        call?.close()?.let { Log.w(TAG, "plugin runtime cleanup failed", it) }
        synchronized(lock) {
            pluginRunningSince.remove(env.id)
            pluginAdopted.remove(env.id)
            pluginCallsInFlight.remove(env.id)
        }
        PluginSessionCommands.clear(env.id)
    }

    /** Delete-time stop: best-effort, bounded, and silent about the plugin being gone. */
    private suspend fun stopPluginRuntimeForDelete(env: LinuxEnvironment) {
        pluginRuntimeFor(env.pluginRuntime)?.let { (plugin, contribution) ->
            pluginRuntime.call(
                plugin, env, null, PluginKind.RuntimeStop, contribution.stop,
                timeoutMs = DELETE_PLUGIN_STOP_TIMEOUT_MS,
            )
        }
        val call = synchronized(lock) { pluginRunning.remove(env.id) }
        call?.close()?.let { Log.w(TAG, "plugin runtime cleanup failed", it) }
        synchronized(lock) {
            pluginRunningSince.remove(env.id)
            pluginAdopted.remove(env.id)
            pluginCallsInFlight.remove(env.id)
        }
        PluginSessionCommands.clear(env.id)
    }

    /** The supervisor exited on its own: the runtime is gone, so the environment reads Stopped. */
    private fun onPluginRuntimeExit(id: Long, call: PluginScriptRunner.PersistentScriptCall) {
        val removed = synchronized(lock) {
            if (pluginRunning[id] === call) {
                pluginRunning.remove(id)
                pluginRunningSince.remove(id)
                true
            } else {
                false
            }
        }
        if (!removed) return
        PluginSessionCommands.clear(id)
        refresh()
    }

    /**
     * A plugin was enabled, disabled, updated or removed: environments whose runtime it
     * provides either resolve again or report unavailable. A runtime whose plugin vanished
     * must not keep running unseen, so its supervisor is closed here — never its scripts,
     * which only run while the plugin is enabled.
     */
    private fun onPluginsChanged() {
        val unavailable = records.filter { env ->
            env.runtime == RuntimeKind.Plugin && pluginRuntimeFor(env.pluginRuntime) == null
        }
        if (unavailable.isEmpty()) {
            refresh()
            return
        }
        unavailable.forEach { env ->
            val stale = synchronized(lock) {
                pluginAdopted.remove(env.id)
                pluginRunningSince.remove(env.id)
                pluginRunning.remove(env.id)
            }
            stale?.let { call ->
                scope.launch {
                    call.close()?.let { Log.w(TAG, "plugin runtime cleanup failed", it) }
                }
            }
            PluginSessionCommands.clear(env.id)
        }
        refresh()
    }

    /**
     * One `runtime.status` call per created plugin environment at backend start: a runtime
     * whose supervisor outlived the app process is adopted as Running instead of being
     * restarted blindly. Runs no scripts in repair mode.
     */
    private suspend fun pluginReconcile() {
        if (RepairMode.requested) return
        val candidates = records.filter {
            it.runtime == RuntimeKind.Plugin &&
                pluginRuntimeCreated(it) &&
                environmentFilesPresent(filesDir, it)
        }
        for (env in candidates) {
            val resolved = pluginRuntimeFor(env.pluginRuntime) ?: continue
            val (plugin, contribution) = resolved
            val result = pluginRuntime.call(
                plugin, env, null, PluginKind.RuntimeStatus, contribution.status,
                timeoutMs = RUNTIME_CALL_TIMEOUT_MS,
            )
            val response = (result as? PluginCallResult.Responded)?.response ?: continue
            if (!response.ok) continue
            when (response.state?.lowercase()) {
                "running" -> {
                    synchronized(lock) {
                        if (env.id !in pluginRunning && env.id !in pluginAdopted) {
                            pluginAdopted += env.id
                            pluginRunningSince[env.id] = System.currentTimeMillis()
                        }
                    }
                    PluginSessionCommands.set(env.id, response.command)
                    refresh()
                }
                "failed" -> failStart(env.id, EnvironmentFailure.PluginScript(response.message ?: response.error))
            }
        }
    }

    /**
     * Slow poll of `runtime.status` for environments whose plugin runtime reads Running —
     * supervised or adopted. The script's state word is authoritative: "stopped" ends the
     * run, "failed" fails the start, anything else leaves the current state alone.
     */
    private suspend fun pluginStatusLoop() {
        while (true) {
            delay(PLUGIN_STATUS_POLL_MS)
            if (!RepairMode.requested) pollPluginStatuses()
        }
    }

    private suspend fun pollPluginStatuses() {
        val active = synchronized(lock) {
            (pluginRunning.keys + pluginAdopted).toList()
        }
        for (id in active) {
            val env = records.find { it.id == id } ?: continue
            val resolved = pluginRuntimeFor(env.pluginRuntime) ?: continue
            val (plugin, contribution) = resolved
            val result = pluginRuntime.call(
                plugin, env, null, PluginKind.RuntimeStatus, contribution.status,
                timeoutMs = RUNTIME_CALL_TIMEOUT_MS,
            )
            val response = (result as? PluginCallResult.Responded)?.response ?: continue
            if (!response.ok) continue
            val state = response.state?.lowercase()
            when (state) {
                "stopped" -> markPluginRuntimeStopped(id)
                "failed" -> {
                    val call = synchronized(lock) {
                        pluginAdopted.remove(id)
                        pluginRunningSince.remove(id)
                        pluginRunning.remove(id)
                    }
                    call?.let {
                        scope.launch {
                            it.close()?.let { error -> Log.w(TAG, "plugin runtime cleanup failed", error) }
                        }
                    }
                    PluginSessionCommands.clear(id)
                    failStart(id, EnvironmentFailure.PluginScript(response.message ?: response.error))
                    refresh()
                }
                "running" -> {
                    if (response.command != null) PluginSessionCommands.set(id, response.command)
                    synchronized(lock) {
                        if (id !in pluginRunning && id !in pluginAdopted) {
                            pluginAdopted += id
                            pluginRunningSince.putIfAbsent(id, System.currentTimeMillis())
                        }
                    }
                    refresh()
                }
            }
        }
    }

    /** The status script says the runtime is down: forget it and close its sessions. */
    private fun markPluginRuntimeStopped(id: Long) {
        val call = synchronized(lock) {
            pluginAdopted.remove(id)
            pluginRunningSince.remove(id)
            pluginRunning.remove(id)
        }
        call?.let {
            scope.launch {
                it.close()?.let { error -> Log.w(TAG, "plugin runtime cleanup failed", error) }
            }
        }
        PluginSessionCommands.clear(id)
        terminals.filter { it.environmentId == id }.map { it.id }.forEach(sessions::close)
        refresh()
    }

    private fun pluginRuntimeCreated(env: LinuxEnvironment): Boolean =
        File(environmentDir(env), PLUGIN_CREATED_NAME).isFile

    private fun markPluginRuntimeCreated(env: LinuxEnvironment): Boolean {
        val written = writeStateMarker(environmentDir(env), PLUGIN_CREATED_NAME)
        if (written) {
            writeStateMarker(environmentDir(env), CREATED_HOOK_MARKER)
            regionChains.completed(RegionContracts.EnvironmentCreate.id, env)
        }
        return written
    }

    /**
     * A plugin-runtime environment's status: unavailable while its plugin is gone or
     * disabled, Running while its runtime is up, Starting while a call is in flight, and
     * otherwise the rootfs install's state with Ready folded into Stopped — plugin
     * environments start through Start, never by opening a terminal on an idle runtime.
     */
    private fun derivePlugin(env: LinuxEnvironment, liveEnvIds: Set<Long>): LinuxEnvironment {
        val resolved = pluginRuntimeFor(env.pluginRuntime)
        val pluginUp = synchronized(lock) {
            env.id in pluginRunning || env.id in pluginAdopted
        }
        val starting = synchronized(lock) {
            env.id in startingIds || env.id in pluginCallsInFlight
        }
        val install = installState(env)
        val (installStatus, installFailure) = idleStatus(env, install)
        val startFailure = synchronized(lock) { startFailures[env.id] }
        val (status, failure) = when {
            resolved == null -> EnvironmentStatus.Failed to EnvironmentFailure.PluginUnavailable
            pluginUp -> EnvironmentStatus.Running to null
            starting || installStatus == EnvironmentStatus.Starting ->
                EnvironmentStatus.Starting to null
            installStatus == EnvironmentStatus.Failed -> EnvironmentStatus.Failed to installFailure
            startFailures.containsKey(env.id) -> EnvironmentStatus.Failed to startFailure
            synchronized(lock) { deleteFailures[env.id] } != null ->
                EnvironmentStatus.Failed to synchronized(lock) { deleteFailures[env.id] }
            installStatus == EnvironmentStatus.Ready -> EnvironmentStatus.Stopped to null
            else -> installStatus to null
        }
        val activity = if (env.id in liveEnvIds) {
            synchronized(lock) { activityState[env.id] }?.toActivity(totalMemoryBytes)
        } else {
            null
        }
        return env.copy(
            storageBytes = synchronized(lock) { storageBytes[env.id] },
            status = status,
            failure = failure,
            startedAt = if (pluginUp) synchronized(lock) { pluginRunningSince[env.id] } else null,
            install = install,
            activity = activity,
        )
    }

    // -- storage -----------------------------------------------------------

    /**
     * Directory sizes refresh on a slow tick — a rootfs holds ~100k files, so walking it every
     * couple of seconds would keep the IO thread busy for nothing the UI shows that fast.
     */
    private suspend fun storageLoop() {
        while (true) {
            scanStorage()
            delay(STORAGE_SCAN_MS)
        }
    }

    private suspend fun scanStorage() {
        val sizes = withContext(Dispatchers.IO) {
            // The mount table is shared by every environment walked below; read it once.
            val mounts = procMountPoints()
            buildMap {
                records.forEach { env ->
                    put(env.id, directorySizeBytes(environmentDir(env), mounts))
                }
            }
        }
        synchronized(lock) {
            if (sizes != storageBytes) {
                storageBytes.clear()
                storageBytes.putAll(sizes)
            } else {
                return
            }
        }
        refresh()
    }

    private fun environmentDir(env: LinuxEnvironment): File =
        File(filesDir, "environments/${env.id}")

    // -- activity ----------------------------------------------------------

    /**
     * CPU and memory come from one /proc pass per sample; the cadence matches the 40-point
     * sparkline the details page draws — two seconds per point keeps a minute of history
     * without reading /proc often enough to matter.
     */
    private suspend fun activityLoop() {
        while (true) {
            delay(ACTIVITY_SAMPLE_MS)
            sampleActivity()
        }
    }

    private suspend fun sampleActivity() {
        val livePids = sessions.pids()
        // One /proc pass feeds both the activity figures and every session's running
        // program; with no live session process there is nothing to read at all.
        val table = if (livePids.isEmpty()) {
            emptyMap()
        } else {
            withContext(Dispatchers.IO) { sampler.processTable() }
        }
        // An unreadable /proc keeps the last published program rather than flashing
        // every session idle; a genuinely empty live set is what clears them.
        if (livePids.isEmpty() || table.isNotEmpty()) updateRunningPrograms(livePids, table)
        if (table.isEmpty()) return
        val envRoots = terminals.mapNotNull { session ->
            livePids[session.id]?.let { session.environmentId to it }
        }.groupBy({ it.first }, { it.second })
        if (envRoots.isEmpty()) return
        val now = System.currentTimeMillis()
        envRoots.forEach { (envId, rootPids) ->
            val tree = processTree(rootPids.toSet(), table)
            val jiffies = tree.sumOf { table[it]?.cpuJiffies ?: 0L }
            val rss = withContext(Dispatchers.IO) { tree.sumOf { sampler.rssBytes(it) ?: 0L } }
            val previous = synchronized(lock) { activityState[envId] }
            val percent = if (previous != null) {
                cpuPercent(previous.cpuJiffies, jiffies, now - previous.at)
            } else {
                0f
            }
            val trend = (previous?.trend.orEmpty() + (percent / 100f).coerceIn(0f, 1f))
                .takeLast(TREND_POINTS)
            synchronized(lock) { activityState[envId] = ActivitySample(jiffies, rss, percent, trend, now) }
        }
        refresh()
    }

    /**
     * Publishes each session's running program into [runningPrograms] from one sampler
     * [table]: a session without a live process reads idle, a live one gets the program
     * its login shell is running. Refreshes the snapshot when the published set changed.
     */
    private fun updateRunningPrograms(livePids: Map<Long, Int>, table: Map<Int, ProcEntry>) {
        var changed = false
        synchronized(lock) {
            for (session in terminals) {
                val running = livePids[session.id]
                    ?.let { sessionRunningProgram(rootPid = it, table = table) }
                if (running == null) {
                    if (runningPrograms.remove(session.id) != null) changed = true
                } else if (runningPrograms[session.id] != running) {
                    runningPrograms[session.id] = running
                    changed = true
                }
            }
        }
        if (changed) refresh()
    }

    private data class ActivitySample(
        val cpuJiffies: Long,
        val rssBytes: Long,
        val cpuPercent: Float,
        val trend: List<Float>,
        val at: Long,
    ) {
        fun toActivity(totalMemory: Long) = EnvironmentActivity(
            memoryBytes = rssBytes,
            memoryTotalBytes = totalMemory,
            cpuPercent = cpuPercent,
            cpuTrend = trend,
        )
    }

    // -- chroot teardown ---------------------------------------------------

    /**
     * Runs ruri's teardown wherever its state can exist and reports whether the
     * rootfs provably ended clean. ruri state is only possible where ruri ran:
     * its tracking file `.rurienv` — which ruri marks immutable — or, since
     * mounts can outlive the file, the `.owners-restored` marker every
     * completed chroot start leaves behind. Records that cannot own ruri state
     * skip the su calls entirely: leaving chroot verifies the teardown first,
     * and asking su anyway would prompt for root on environments that never
     * needed it. A missing rootfs has nothing to tear down — and `ruri -U`
     * exits nonzero on a missing directory, so it must not be invoked there.
     *
     * With the tracking file gone the only possible residue is mounts, and
     * only the mount-master probe can see them — the app's own /proc/mounts
     * cannot (KernelSU) — so [ChrootLaunch.teardownProbeSpec] alone decides;
     * clean means done without running `ruri -U` at all. With the file present
     * the ordered [ChrootLaunch.teardownSteps] run: `ruri -U` first — its exit
     * status is not the verdict — then the probe, and on residue
     * [ChrootLaunch.recoverSpec] once before judging again, because a corrupt
     * `.rurienv` stops `ruri -U` before it unmounts anything and its mount
     * sweep only matches the canonical spelling. Delete relies on the true to
     * allow rm -rf — mounts left under the rootfs are the accident
     * doc/runtime.md warns about; stop and the pre-start ownership pass ignore
     * a false and try again next time.
     */
    private suspend fun runChrootTeardown(env: LinuxEnvironment): Boolean {
        val dir = environmentDir(env)
        val rootfsDir = environmentRootfsDir(filesDir, env)
        if (!rootfsDir.isDirectory) return true
        val tracked = File(rootfsDir, ChrootLaunch.RURI_ENV_FILE).isFile
        val started = env.runtime == RuntimeKind.Chroot &&
            File(dir, ChrootOwnership.RESTORED_NAME).isFile
        if (!tracked && !started) return true
        // Ruri state exists or may exist but su cannot run the checks: the
        // files cannot be cleaned or proven clean, so the caller must fail
        // honestly rather than delete around the immutable .rurienv.
        val freshPaths = suPaths()
        if (freshPaths.suPath == null) return false
        val rootfs = rootfsDir.path
        if (!tracked &&
            runLaunchSpec(
                ChrootLaunch.teardownProbeSpec(freshPaths, rootfs),
                TEARDOWN_TIMEOUT_MS,
            ).ok
        ) {
            // A stray `.ruri_umounted` needs no handling here: ruri removes it
            // on the next launch and exports exclude it.
            return true
        }
        var clean = false
        for (step in ChrootLaunch.teardownSteps(freshPaths, rootfs)) {
            when (step) {
                is ChrootTeardownStep.Stop -> {
                    // A failed ruri -U is not the verdict — the probe below is.
                    runLaunchSpec(step.spec, TEARDOWN_TIMEOUT_MS)
                }
                is ChrootTeardownStep.VerifyUnmounted -> {
                    clean = runLaunchSpec(
                        ChrootLaunch.teardownProbeSpec(freshPaths, step.rootfs),
                        TEARDOWN_TIMEOUT_MS,
                    ).ok
                    if (!clean) {
                        runLaunchSpec(
                            ChrootLaunch.recoverSpec(freshPaths, step.rootfs),
                            TEARDOWN_TIMEOUT_MS,
                        )
                        clean = runLaunchSpec(
                            ChrootLaunch.teardownProbeSpec(freshPaths, step.rootfs),
                            TEARDOWN_TIMEOUT_MS,
                        ).ok
                    }
                }
            }
        }
        return clean
    }

    /**
     * [paths] with su resolved again: KernelSU's su "exists" only for authorized uids
     * and that answer can change while the app runs.
     */
    private fun suPaths(): RuntimePaths = paths.copy(suPath = findSuPath())

    private fun ownershipDiagnostics(outcome: LaunchOutcome?): SuDiagnostics =
        SuDiagnostics(
            step = SuStep.Ownership,
            kind = outcome?.let { suFailureKind(it.spawned, it.timedOut, it.exitCode) }
                ?: SuFailureKind.NoExitStatus,
            suPath = outcome?.suPath,
            exitCode = outcome?.exitCode,
            output = outcome?.output?.let(::suOutputHead),
        )

    companion object {
        /** Wires the backend over the app's shared stores; the installers are singletons. */
        fun create(context: Context): RealEnvironmentBackend {
            val app = context.applicationContext
            migrateEnvironmentPreferences(app)
            val preferences = app.getSharedPreferences("environments", Context.MODE_PRIVATE)
            val chrootLeave = ChrootLeave.settings(app)
            val termux = TermuxInstalls.installer(app)
            val rootfs = RootfsInstalls.installer(app)
            val sessions = RealSessions.host(app)
            val imports = BackupImportJobs.imports(app)
            // The quick-add row names each new Termux environment after the distribution
            // label, numbered on duplicates like the creation screen's own rule.
            val termuxBaseName = app.getString(Distribution.Termux.label)
            val paths = runtimePaths(app)
            val profiles = RuntimeProfiles.store(app)
            val pluginRuntime = PluginRuntime(app)
            val programs = PluginPrograms(
                app, CoroutineScope(SupervisorJob() + Dispatchers.Default), PluginHosts.store(app),
                pluginRuntime, profiles.profiles,
                PluginHosts.regionRegistry(app.filesDir),
                breaker = PluginHosts.regionBreaker(app.filesDir),
            )
            return RealEnvironmentBackend(
                preferences = preferences,
                termux = termux,
                rootfsInstaller = rootfs,
                imports = imports,
                paths = paths,
                sessions = sessions,
                profiles = profiles,
                probe = RuntimeProbes.probe(app),
                pluginRuntime = pluginRuntime,
                plugins = PluginHosts.store(app).plugins,
                pluginsLoaded = PluginHosts.store(app)::awaitLoaded,
                totalMemoryBytes = deviceTotalMemory(app),
                termuxBaseName = termuxBaseName,
                chrootCanLeave = chrootLeave.enabled,
                awaitPluginsLoaded = PluginHosts.store(app)::awaitLoaded,
                localeTag = { uiLocaleTag(app) },
                onEnvironmentsDeleted = { gone ->
                    gone.forEach { PluginEntryStore.dropEnvironment(app, it) }
                    programs.onEnvironmentsDeleted(gone)
                },
                programs = programs,
            )
        }

        /**
         * The records file was named for the prototype's example data; user environments
         * saved under it move to the plainly named file once, then the old one is emptied.
         */
        private fun migrateEnvironmentPreferences(app: Context) {
            val legacy = app.getSharedPreferences("mock_environments", Context.MODE_PRIVATE)
            if (legacy.all.isEmpty()) return
            val preferences = app.getSharedPreferences("environments", Context.MODE_PRIVATE)
            legacy.all.forEach { (key, value) ->
                when (value) {
                    is String -> preferences.edit { putString(key, value) }
                    is Int -> preferences.edit { putInt(key, value) }
                    is Long -> preferences.edit { putLong(key, value) }
                    is Float -> preferences.edit { putFloat(key, value) }
                    is Boolean -> preferences.edit { putBoolean(key, value) }
                    is Set<*> -> @Suppress("UNCHECKED_CAST") preferences.edit {
                        putStringSet(key, value as Set<String>)
                    }
                }
            }
            legacy.edit { clear() }
        }

        /** Total RAM for the memory metric's denominator. */
        private fun deviceTotalMemory(context: Context): Long {
            val manager = context.getSystemService(android.app.ActivityManager::class.java) ?: return 0L
            val info = android.app.ActivityManager.MemoryInfo()
            manager.getMemoryInfo(info)
            return info.totalMem
        }

        const val TAG = "RealEnvironmentBackend"
        const val FIRST_SESSION_ID = 1_000_000L
        const val STORAGE_SCAN_MS = 20_000L
        const val ACTIVITY_SAMPLE_MS = 2_000L
        const val TREND_POINTS = 40
        const val TEARDOWN_TIMEOUT_MS = 30_000L
        const val RESTORE_TIMEOUT_MS = 120_000L
        /** The chown/chmod walk over a whole rootfs is heavier than the restore's. */
        const val HANDBACK_TIMEOUT_MS = 180_000L
        const val DELETE_TIMEOUT_MS = 120_000L
        /** One-shot `runtime.*` calls (create, stop, status) and the delete-time stop script. */
        const val RUNTIME_CALL_TIMEOUT_MS = 120_000L
        /** How long `runtime.start` may take to answer before the call counts as timed out. */
        const val RUNTIME_START_RESPONSE_TIMEOUT_MS = 120_000L
        /** The delete path cannot wait on a graceful plugin shutdown for long. */
        const val DELETE_PLUGIN_STOP_TIMEOUT_MS = 30_000L
        /** How often `runtime.status` is polled for environments whose plugin runtime reads Running. */
        const val PLUGIN_STATUS_POLL_MS = 60_000L
        /** Marker that `runtime.create` already ran for this environment's plugin runtime. */
        const val PLUGIN_CREATED_NAME = "plugin-runtime-created"
        const val CREATED_HOOK_MARKER = ".hook-created"
    }
}

internal data class LaunchOutcome(
    val suPath: String,
    val spawned: Boolean,
    val timedOut: Boolean,
    val exitCode: Int?,
    val output: String?,
) {
    val ok: Boolean get() = !timedOut && exitCode == 0
}

/**
 * Runs a LaunchSpec to completion with a timeout; used for ruri teardown, ownership
 * restore, deletes and elevated passwd writes, not sessions. The output is captured
 * bounded — merged stdout and stderr — because a failed su run's first lines are what
 * the problem report needs; a run that succeeds quietly captures nothing.
 *
 * A spec fed to a shell on stdin gets a progress watchdog prepended: the script's own
 * shell dumps every /proc/<pid>/stat row's pid, ppid and utime+stime into a table file
 * every few seconds while it lives. Long passes — deleting or re-owning a whole rootfs —
 * can legitimately outlive [timeoutMs] on a big tree, so the wait ends on the work
 * going quiet instead of on the clock: every new jiffies reading buys another
 * [timeoutMs], while a run that never reports still dies on schedule. The app cannot
 * read the root processes' /proc entries itself (SELinux), which is why the signal has
 * to come from inside the script; where /proc is absent the table stays empty and the
 * fixed timeout applies unchanged.
 */
internal suspend fun runLaunchSpec(spec: LaunchSpec, timeoutMs: Long): LaunchOutcome =
    withContext(Dispatchers.IO) {
        val stdinScript = spec.stdinScript
        val progress = stdinScript?.let { launchProgressFiles(spec) }
        val effectiveSpec = if (progress != null && stdinScript != null) {
            spec.copy(stdinScript = launchProgressPreamble(progress) + stdinScript)
        } else {
            spec
        }
        try {
            val process = try {
                ProcessBuilder(listOf(spec.executable) + spec.arguments).apply {
                    environment().clear()
                    environment().putAll(spec.environment)
                    directory(File(spec.workingDirectory))
                    redirectErrorStream(true)
                }.start()
            } catch (e: Exception) {
                return@withContext LaunchOutcome(spec.executable, false, false, null, e.toString())
            }
            process.feedStdinScript(effectiveSpec)
            val output = OutputBuffer(LAUNCH_OUTPUT_LIMIT)
            val drain = ProcessOutputDrain(process.inputStream, output::accept)
            drain.start()
            val finished = if (progress != null) {
                awaitLaunchProgress(process, progress.meta, progress.table, timeoutMs)
            } else {
                process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            }
            if (!finished) {
                process.destroyForcibly()
                process.waitFor(10, TimeUnit.SECONDS)
            }
            drain.finish()
            LaunchOutcome(
                suPath = spec.executable,
                spawned = true,
                timedOut = !finished,
                exitCode = if (finished) process.exitValue() else null,
                output = output.text().ifEmpty { null },
            )
        } finally {
            progress?.awaitCleanup()
        }
    }

/** The three files a progress-watched launch shares with its script; [delete] removes them. */
private class LaunchProgress(
    val meta: File,
    val table: File,
    val tmp: File,
) {
    fun delete() {
        meta.delete()
        table.delete()
        tmp.delete()
    }

    /**
     * The watchdog removes its own files once it notices the script is gone, but it can
     * still be mid-scan when the launch returns and a late write would recreate them
     * after [delete]; give it a moment to finish first. A watchdog that never wakes —
     * its loop is bounded but the shell may be wedged — only costs the wait.
     */
    suspend fun awaitCleanup() {
        val deadline = System.currentTimeMillis() + LAUNCH_CLEANUP_WAIT_MS
        while (System.currentTimeMillis() < deadline &&
            (meta.exists() || table.exists() || tmp.exists())
        ) {
            delay(LAUNCH_CLEANUP_POLL_MS)
        }
        delete()
    }
}

/** Unique progress paths inside the spec's working directory; null when they cannot be made. */
private fun launchProgressFiles(spec: LaunchSpec): LaunchProgress? {
    val dir = File(spec.workingDirectory)
    return try {
        LaunchProgress(
            File.createTempFile("zt-launch-meta-", ".txt", dir),
            File.createTempFile("zt-launch-table-", ".txt", dir),
            File.createTempFile("zt-launch-tmp-", ".txt", dir),
        )
    } catch (e: IOException) {
        Log.w(RealEnvironmentBackend.TAG, "Failed to create launch progress files in ${dir.absolutePath}", e)
        null
    }
}

/**
 * The shell preamble prepended to a stdin-fed spec: a background subshell rewrites
 * [LaunchProgress.table] every five seconds with one `pid ppid jiffies` row per
 * /proc/<pid>/stat until the script's shell exits, and the script records its own pid
 * plus the watchdog's into [LaunchProgress.meta]. The dump uses only POSIX builtins —
 * read, set, printf — so it runs wherever /proc exists; without /proc the table stays
 * empty and the caller's fixed timeout applies. The meta write is best-effort: under
 * `set -e` a failed redirect must not keep the real script from running.
 *
 * The watchdog is orphaned when the script's shell exits, so it re-checks `kill -0`
 * per stat row, before each table swap and inside its sleep: once the script is gone
 * it stops writing and removes the three files within about a second, which is what
 * [LaunchProgress.awaitCleanup] waits for before deleting them itself.
 */
private fun launchProgressPreamble(progress: LaunchProgress): String {
    val meta = ChrootLaunch.shellQuote(progress.meta.absolutePath)
    val table = ChrootLaunch.shellQuote(progress.table.absolutePath)
    val tmp = ChrootLaunch.shellQuote(progress.tmp.absolutePath)
    return """
        (
          i=0
          while [ ${'$'}i -lt 7200 ] && kill -0 ${'$'}${'$'} 2>/dev/null; do
            : > $tmp
            for f in /proc/[0-9]*/stat; do
              kill -0 ${'$'}${'$'} 2>/dev/null || break
              IFS=' ' read -r pid rest0 2>/dev/null < ${'$'}f || continue
              rest=${'$'}{rest0##*) }
              set -- ${'$'}rest
              [ ${'$'}# -ge 13 ] || continue
              printf '%s %s %s\n' ${'$'}pid ${'$'}2 "$(( ${'$'}{12} + ${'$'}{13} ))" >> $tmp
            done
            kill -0 ${'$'}${'$'} 2>/dev/null && mv -f $tmp $table
            s=0
            while [ ${'$'}s -lt 5 ] && kill -0 ${'$'}${'$'} 2>/dev/null; do
              sleep 1
              s=$((s + 1))
            done
            i=$((i + 1))
          done
          rm -f $meta $table $tmp
        ) &
        printf '%s %s\n' ${'$'}${'$'} "$!" > $meta || true
    """.trimIndent() + "\n"
}

/**
 * The CPU jiffies (utime+stime) of every process in [table]'s `pid ppid jiffies` rows
 * that descends from [rootPid] without passing through [watcherPid] — the watchdog's
 * own subtree is excluded so its sampling cannot fake progress.
 */
internal fun launchProgressJiffies(table: String, rootPid: Long, watcherPid: Long): Long {
    val procs = HashMap<Long, Pair<Long, Long>>()
    for (line in table.lineSequence()) {
        val parts = line.trim().split(' ')
        if (parts.size != 3) continue
        val pid = parts[0].toLongOrNull() ?: continue
        val ppid = parts[1].toLongOrNull() ?: continue
        val jiffies = parts[2].toLongOrNull() ?: continue
        procs[pid] = ppid to jiffies
    }
    var total = 0L
    for ((pid, stat) in procs) {
        var cur = pid
        var hops = 0
        var inTree = false
        while (hops++ < 64) {
            if (cur == watcherPid) break
            if (cur == rootPid) {
                inTree = true
                break
            }
            val parent = procs[cur]?.first ?: break
            cur = parent
        }
        if (inTree) total += stat.second
    }
    return total
}

/**
 * Waits for [process] like [timeoutMs] does, but lets the script's own progress
 * readings extend the deadline: before the first reading the full [timeoutMs] applies,
 * and every new jiffies total buys another [timeoutMs] — a run that keeps reporting
 * CPU time is never cut off for being slow, only for going quiet. [metaFile] carries
 * the script shell's pid and the watchdog's, which bound the tree
 * [launchProgressJiffies] sums over; until it lands the fixed deadline stands.
 */
internal suspend fun awaitLaunchProgress(
    process: Process,
    metaFile: File,
    tableFile: File,
    timeoutMs: Long,
    pollMs: Long = LAUNCH_PROGRESS_POLL_MS,
): Boolean {
    var rootPid = -1L
    var watcherPid = -1L
    var lastJiffies = -1L
    var deadline = System.currentTimeMillis() + timeoutMs
    while (true) {
        if (process.waitFor(pollMs, TimeUnit.MILLISECONDS)) return true
        val now = System.currentTimeMillis()
        if (rootPid < 0) {
            val meta = try {
                metaFile.takeIf { it.isFile }?.readText()?.trim()
            } catch (_: IOException) {
                null
            }
            val fields = meta?.split(' ')
            if (fields != null && fields.size >= 2) {
                rootPid = fields[0].toLongOrNull() ?: -1L
                watcherPid = fields[1].toLongOrNull() ?: -1L
            }
        }
        if (rootPid > 0 && watcherPid > 0) {
            val jiffies = try {
                tableFile.takeIf { it.isFile }?.readText()?.let {
                    launchProgressJiffies(it, rootPid, watcherPid)
                }
            } catch (_: IOException) {
                null
            }
            if (jiffies != null && jiffies != lastJiffies) {
                lastJiffies = jiffies
                deadline = now + timeoutMs
            }
        }
        if (now >= deadline) return false
    }
}

private const val LAUNCH_OUTPUT_LIMIT = 64 * 1024
private const val LAUNCH_PROGRESS_POLL_MS = 1_000L
private const val LAUNCH_CLEANUP_WAIT_MS = 5_000L
private const val LAUNCH_CLEANUP_POLL_MS = 50L

/**
 * The environments a foreground chroot sweep may tear down: only ones that
 * cannot be live — not starting, not being deleted, and not reading Running
 * or Starting — because their mounts can only be residue. [busyIds] carries
 * the lifecycle sets the derived status can lag (startingIds, deletingIds).
 */
internal fun chrootTeardownCandidates(
    environments: List<LinuxEnvironment>,
    busyIds: Set<Long>,
): List<LinuxEnvironment> =
    environments.filter {
        it.id !in busyIds &&
            it.status != EnvironmentStatus.Running &&
            it.status != EnvironmentStatus.Starting
    }

/**
 * Whether [envDir]'s environment still owes its one-time chroot ownership restore. Until
 * the marker lands the environment must read Stopped and refuse session records: a
 * terminal opened on "Ready" spawns through SessionHost.transport, which never passes
 * start() — and with it prepareChrootRootfs — so an unguarded path would run the rootfs
 * with owners and special bits still wrong. Other runtimes never restore.
 */
internal fun chrootRestorePending(envDir: File, runtime: RuntimeKind): Boolean =
    runtime == RuntimeKind.Chroot && !File(envDir, ChrootOwnership.RESTORED_NAME).isFile

/**
 * Whether a plugin script may launch a session inside [environment]. A backup
 * export packing the environment refuses scripts on every runtime — their
 * writes would land inside tar's walk. Only chroot needs the rest of the
 * check: ruri's mounts live in the shared mount-master namespace and the
 * environment's own lifecycle is the only thing that tears them down, so a
 * script process on an environment that cannot own them — not running, or
 * still owed its ownership restore — leaves them behind with no one to remove
 * them, the same reason session records refuse those states.
 * [viaSessionRecord] marks the `run: "session"` contribution path, which
 * registers a terminal session right after its spec is built; like a terminal
 * it may use a Ready environment, which then goes live and owns the mounts.
 * Every other script call needs a running environment.
 */
internal fun pluginScriptSessionAllowed(
    envDir: File,
    environment: LinuxEnvironment,
    viaSessionRecord: Boolean,
): Boolean {
    // A backup export is packing the rootfs: writes a script session would
    // make land inside tar's walk and leak into the package — on every
    // runtime, since PRoot and chroot-ng sessions share the packed tree too.
    if (ExportGate.exporting(environment.id)) return false
    if (environment.runtime != RuntimeKind.Chroot) return true
    if (chrootRestorePending(envDir, environment.runtime)) return false
    return if (viaSessionRecord) {
        environment.status == EnvironmentStatus.Running ||
            environment.status == EnvironmentStatus.Ready
    } else {
        environment.status == EnvironmentStatus.Running
    }
}

/**
 * Writes an empty marker file into [dir], creating it; false when the write fails so the
 * caller fails the operation honestly instead of losing the record that it already ran.
 */
internal fun writeStateMarker(dir: File, name: String): Boolean =
    try {
        File(dir, name).apply { parentFile?.mkdirs() }.writeText("")
        true
    } catch (e: IOException) {
        Log.w(RealEnvironmentBackend.TAG, "Failed to write state marker ${dir.absolutePath}/$name", e)
        false
    }

/**
 * Total bytes under [root], without following symlinks — the same rule the documents provider
 * uses for deletes, so a link inside can never count (or later delete) outside files. The walk
 * stays on nio Paths: java.io.File listings abort the process on names that are not valid
 * modified UTF-8, which a Linux guest can create freely.
 *
 * A path listed in [mountPoints] that sits on another device than its parent is a mount point
 * and is not entered: what sits inside belongs to the mounted filesystem, not to the
 * environment — a live /sdcard bind once added gigabytes of shared storage to a running
 * environment's reported size. Same-device binds (ruri mounts the rootfs onto itself and app
 * directories into it) share the parent's device and keep counting: their files are the
 * environment's own. Mount points outside [root] do not bound the walk, and an unreadable
 * mount table keeps the old behavior of counting everything.
 * Hardlinked names share one inode and count once — uutils coreutils ships that way, and
 * counting every name inflated an environment to 1.8 GB.
 */
internal fun directorySizeBytes(
    root: File,
    mountPoints: Set<String> = procMountPoints(),
    fileStat: (File) -> FileStat? = ::posixFileStat,
): Long {
    if (!root.exists()) return 0
    val prefix = "${root.canonicalPath.trimEnd('/')}/"
    val mounted = mountPoints.mapNotNullTo(HashSet()) { point ->
        point.takeIf { it.startsWith(prefix) }?.removePrefix(prefix)
    }
    val seenInodes = HashSet<Pair<Long, Long>>()
    var total = 0L
    var unreadable = 0
    val pending = ArrayDeque<Pair<Path, String>>()
    pending.add(root.toPath() to "")
    // A path that vanished mid-walk is a race, not damage; only a still-present
    // entry that cannot be measured counts toward the warning below.
    fun noteUnreadable(path: Path) {
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) unreadable++
    }
    while (pending.isNotEmpty()) {
        val (path, rel) = pending.removeLast()
        if (Files.isSymbolicLink(path)) {
            // A link's st_size is the byte length of the path it points at; the target's
            // own bytes never count.
            val size = linkSize(path)
            if (size != null) total += size else noteUnreadable(path)
        } else if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            var dirDev: Long? = null
            var dirDevRead = false
            for (child in listDirEntries(path)) {
                val name = child.fileName?.toString().orEmpty()
                val childRel = if (rel.isEmpty()) name else "$rel/$name"
                if (childRel in mounted) {
                    // A mount point bounds the walk only when it carries another
                    // filesystem: ruri bind-mounts the rootfs onto itself and app
                    // directories into it, and those share the parent's device —
                    // skipping every mount point reported a running environment
                    // as empty because its whole rootfs is a mount point.
                    if (!dirDevRead) {
                        dirDev = fileStat(path.toFile())?.dev
                        dirDevRead = true
                        if (dirDev == null) noteUnreadable(path)
                    }
                    val childDev = fileStat(child.toFile())?.dev
                    if (childDev == null) noteUnreadable(child)
                    if (childDev == null || dirDev == null || childDev != dirDev) {
                        continue
                    }
                }
                pending.add(child to childRel)
            }
        } else {
            val st = fileStat(path.toFile())
            // Only st_nlink > 1 can hide a hardlink twin; those pay the dedup cost.
            // An unreadable stat falls back to a plain size read; one that also fails
            // is counted so the walk does not silently under-report.
            if (st == null) {
                val size = fileSize(path)
                if (size != null) total += size else noteUnreadable(path)
            } else if (st.links <= 1 || seenInodes.add(st.dev to st.ino)) {
                total += st.size
            }
        }
    }
    if (unreadable > 0) {
        Log.w(
            RealEnvironmentBackend.TAG,
            "environment size walk could not measure $unreadable entries under ${root.absolutePath}",
        )
    }
    return total
}

/**
 * What one stat(2) tells the size walk: identity for hardlink dedup, link count to skip the
 * dedup cost on ordinary files, and size so a counted file is not stat'ed twice.
 */
internal data class FileStat(val dev: Long, val ino: Long, val links: Long, val size: Long)

private fun posixFileStat(file: File): FileStat? =
    try {
        val st = Os.stat(file.absolutePath)
        FileStat(st.st_dev, st.st_ino, st.st_nlink, st.st_size)
    } catch (_: ErrnoException) {
        null
    }

/**
 * Canonical paths of every mount point visible to this process, read from the mount table.
 * The size walk refuses to cross them: a mounted directory or file counts its own entry only —
 * what sits inside belongs to the mounted filesystem, not to the environment. Paths with
 * spaces arrive octal-escaped (\040) and are unescaped before resolving.
 */
internal fun procMountPoints(): Set<String> =
    try {
        File("/proc/self/mounts").useLines { lines ->
            lines.mapNotNullTo(HashSet()) { line ->
                val point = line.substringAfter(' ').substringBefore(' ')
                if (point.isEmpty()) {
                    null
                } else {
                    try {
                        File(unescapeMountPath(point)).canonicalPath
                    } catch (_: IOException) {
                        null
                    }
                }
            }
        }
    } catch (_: IOException) {
        emptySet()
    }

private val MOUNT_ESCAPE = Regex("\\\\([0-7]{3})")

private fun unescapeMountPath(path: String): String =
    MOUNT_ESCAPE.replace(path) { it.groupValues[1].toInt(8).toChar().toString() }

/**
 * Delete preparation for one environment, in the only safe order: every session process
 * is reaped before ruri -U runs. A container still inside mount_mountpoints has not
 * chrooted yet, so ruri's own /proc scan cannot find it — unmounting first would verify
 * an empty mount table that a dying ruri then populates after rm -rf has started. The
 * first session that will not die stops the sequence: its process may still be mounting.
 */
internal suspend fun prepareEnvironmentDelete(
    sessionIds: List<Long>,
    closeSession: suspend (Long) -> Boolean,
    teardown: suspend () -> Boolean,
): EnvironmentFailure.Delete? {
    for (sessionId in sessionIds) {
        if (!closeSession(sessionId)) return EnvironmentFailure.Delete.Sessions
    }
    return if (teardown()) null else EnvironmentFailure.Delete.Mounts
}

private fun linkSize(path: Path): Long? =
    // Files.size has no LinkOption overload on Android; lstat's st_size of a link is
    // the byte length of the path it points at.
    try {
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            .size()
    } catch (_: IOException) {
        null
    }

private fun fileSize(path: Path): Long? =
    try {
        Files.size(path)
    } catch (_: IOException) {
        null
    }
