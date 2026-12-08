package dev.zerotermux.environment.data

import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import dev.zerotermux.common.RepairMode
import dev.zerotermux.common.deleteTree
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentActivity
import dev.zerotermux.environment.EnvironmentFailure
import dev.zerotermux.environment.EnvironmentRecordsFailure
import dev.zerotermux.environment.EnvironmentSnapshot
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.FIRST_USER_ENVIRONMENT_ID
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RootfsInstall
import dev.zerotermux.environment.RootfsSource
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeSupport
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.environment.formatBytes
import dev.zerotermux.environment.profileFor
import dev.zerotermux.runtime.ChrootTeardownStep
import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.runtime.RuntimePaths
import dev.zerotermux.runtime.data.ChrootLaunch
import dev.zerotermux.terminal.data.SessionHost
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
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
 * The real [EnvironmentBackend]: the same records the mock keeps, but every status, session,
 * run reading and byte count comes from what is actually on the device. An environment is
 * Running exactly while at least one of its session processes is alive; storage is the size of
 * its directory; memory and CPU are sampled from /proc; delete removes its files.
 *
 * Environments whose files can never exist — local `.ztpreview` imports carry only a name —
 * stay Stopped and fail a start with the environment-unsupported check, the same copy a
 * package that declares no usable runtime gets.
 */
internal class RealEnvironmentBackend(
    private val preferences: SharedPreferences,
    private val termux: TermuxInstaller,
    private val rootfsInstaller: RootfsInstaller,
    private val paths: RuntimePaths,
    private val sessions: SessionHost,
    private val profiles: RuntimeProfileStore,
    private val probe: RuntimeProbe,
    private val totalMemoryBytes: Long,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) : EnvironmentBackend {

    private val filesDir = File(paths.filesDir)
    private val loadedRecords = readEnvironmentRecords(preferences)
    private val recordsFailure = (loadedRecords as? EnvironmentRecords.Unreadable)
        ?.let { EnvironmentRecordsFailure.Unreadable }
    private val records = CopyOnWriteArrayList(
        (loadedRecords as? EnvironmentRecords.Loaded)?.environments.orEmpty(),
    )
    private val terminals = CopyOnWriteArrayList<TerminalSession>()
    private var termuxEnabled = preferences.getBoolean("termux_enabled", false)
    private var termuxLastUsedAt: Long? = null
    private var nextSessionId = FIRST_SESSION_ID
    private var nextId = maxOf(
        preferences.getLong("next_environment_id", FIRST_USER_ENVIRONMENT_ID),
        (records.maxOfOrNull { it.id } ?: (FIRST_USER_ENVIRONMENT_ID - 1L)) + 1L,
    )

    /** env id → when it first went Running in the current run; cleared when nothing lives. */
    private val runningSince = mutableMapOf<Long, Long>()
    /** env id → why its last start was refused; install failures live on the installers instead. */
    private val startFailures = mutableMapOf<Long, EnvironmentFailure?>()
    /** env ids whose chroot start is waiting on the su request; they read Starting meanwhile. */
    private val startingIds = mutableSetOf<Long>()
    private val storageBytes = mutableMapOf<Long, Long>()
    private val activityState = mutableMapOf<Long, ActivitySample>()
    private val sampler = ProcSampler()
    /** Serializes the small mutable bookkeeping the collectors and UI calls touch concurrently. */
    private val lock = Any()
    /** Serializes deletes so a check-then-delete sequence can never interleave with a start. */
    private val deleteMutex = Mutex()
    /** env ids whose files are being removed; start refuses them while the delete runs. */
    private val deletingIds = mutableSetOf<Long>()

    private val _snapshot = MutableStateFlow(computeSnapshot())
    override val snapshot: StateFlow<EnvironmentSnapshot> = _snapshot

    init {
        scope.launch { termux.state.collect { refresh() } }
        scope.launch { rootfsInstaller.states.collect { refresh() } }
        scope.launch { sessions.changes.collect { refresh() } }
        scope.launch { storageLoop() }
        scope.launch { activityLoop() }
    }

    override suspend fun cancelInstall(id: Long) {
        val env = currentEnvironment(id) ?: return
        when {
            env.distribution == Distribution.Termux -> termux.cancelAndWait()
            env.rootfs != null -> rootfsInstaller.cancelAndWait(id)
        }
    }

    override fun resumeInstalls() {
        // Repair mode leaves every install alone: resuming one is exactly what a broken
        // setup must not do, and the flag was set from the launch intent before this ran.
        if (RepairMode.requested) return
        if (termuxEnabled) termux.install()
        records.filter { it.rootfs != null }.forEach(rootfsInstaller::autoResume)
    }

    // -- lifecycle ---------------------------------------------------------

    override suspend fun start(id: Long) {
        val env = currentEnvironment(id) ?: return
        if (synchronized(lock) { id in deletingIds }) return
        if (env.distribution == Distribution.Termux) {
            if (env.status in setOf(EnvironmentStatus.Stopped, EnvironmentStatus.Failed, EnvironmentStatus.Ready)) {
                termux.install()
            }
            return
        }
        // An unfinished catalog install resumes from where it stopped, like the mock's Start.
        if (env.rootfs != null && !rootfsInstaller.installed(env)) {
            rootfsInstaller.install(env)
            return
        }
        if (env.status !in setOf(EnvironmentStatus.Stopped, EnvironmentStatus.Failed, EnvironmentStatus.Ready)) {
            return
        }
        if (!environmentFilesPresent(filesDir, env)) {
            failStart(id, EnvironmentFailure.RuntimeCheck(RuntimeSupport.EnvironmentUnsupported))
            return
        }
        // chroot asks for root here — the one place besides picking the runtime in the UI —
        // and the environment reads Starting while the request is in flight.
        if (env.runtime == RuntimeKind.Chroot) {
            synchronized(lock) { startingIds += id }
            refresh()
            probe.requestRoot()
        }
        val support = probe.environmentSupport(env)
        if (support != RuntimeSupport.Supported) {
            synchronized(lock) { startingIds -= id }
            failStart(id, EnvironmentFailure.RuntimeCheck(support))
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
        val session = sessionForStart(env)
        val profile = profiles.profiles.value.profileFor(env)
        val spawned = withContext(Dispatchers.IO) { sessions.ensure(session, env, profile) }
        if (!spawned) {
            failStart(id, null)
        }
        // Running is derived from the live process; sessions.changes triggers the refresh.
        refresh()
    }

    override fun stop(id: Long) {
        val env = currentEnvironment(id) ?: return
        val envSessionIds = terminals.filter { it.environmentId == id }.map { it.id }
        if (env.runtime == RuntimeKind.Chroot) {
            // ruri -U kills the container's processes and unmounts before the su wrappers go.
            scope.launch(Dispatchers.IO) {
                runChrootTeardown(env, verify = false)
                envSessionIds.forEach(sessions::close)
                finishStop(id)
            }
        } else {
            envSessionIds.forEach(sessions::close)
            finishStop(id)
        }
    }

    private fun finishStop(id: Long) {
        terminals.removeAll { it.environmentId == id }
        synchronized(lock) {
            runningSince.remove(id)
            startFailures.remove(id)
            startingIds.remove(id)
            activityState.remove(id)
        }
        refresh()
    }

    override fun repair(id: Long) {
        val env = currentEnvironment(id) ?: return
        if (env.status != EnvironmentStatus.Failed) return
        synchronized(lock) { startFailures.remove(id) }
        when {
            env.distribution == Distribution.Termux -> termux.install()
            env.rootfs != null -> rootfsInstaller.reset(id)
        }
        refresh()
    }

    override fun openSession(id: Long): Long? {
        val existing = terminalsOf(id).firstOrNull() ?: return newSession(id)
        touchSession(existing.id)
        return existing.id
    }

    override fun newSession(id: Long): Long? {
        if (synchronized(lock) { id in deletingIds }) return null
        val env = currentEnvironment(id) ?: return null
        if (env.status !in setOf(EnvironmentStatus.Running, EnvironmentStatus.Ready)) return null
        // No session record before the chroot ownership restore: SessionHost.transport
        // spawns ruri straight from the record and never passes through start().
        if (chrootRestorePending(environmentDir(env), env.runtime)) return null
        val now = System.currentTimeMillis()
        val session = TerminalSession(
            id = nextSessionId(),
            environmentId = id,
            number = (terminals.filter { it.environmentId == id }.maxOfOrNull { it.number } ?: 0) + 1,
            directory = "~",
            lastCommand = null,
            lastActiveAt = now,
        )
        terminals += session
        markUsed(id, now)
        refresh()
        return session.id
    }

    override fun closeSession(sessionId: Long) {
        sessions.close(sessionId)
        terminals.removeAll { it.id == sessionId }
        refresh()
    }

    override fun touchSession(sessionId: Long) {
        val session = terminals.find { it.id == sessionId } ?: return
        val now = System.currentTimeMillis()
        terminals.removeIf { it.id == sessionId }
        terminals += session.copy(lastActiveAt = now)
        markUsed(session.environmentId, now)
        refresh()
    }

    // -- records -----------------------------------------------------------

    override fun createEnvironment(
        distribution: Distribution,
        name: String,
        runtime: RuntimeKind,
        declaredRuntimes: Set<RuntimeKind>?,
        profileId: String?,
        rootfs: RootfsSource?,
    ): Long {
        val id = nextEnvironmentId()
        val environment = newEnvironmentRecord(id, distribution).copy(
            customName = normalizedName(name),
            runtime = runtime,
            declaredRuntimes = declaredRuntimes,
            profileId = profileId,
            rootfs = rootfs,
        )
        records += environment
        persist()
        if (rootfs != null) rootfsInstaller.install(environment)
        refresh()
        return id
    }

    override fun enableTermux(): Long {
        termuxEnabled = true
        preferences.edit { putBoolean("termux_enabled", true) }
        termux.install()
        refresh()
        return TERMUX_ENVIRONMENT_ID
    }

    override fun resetExamples(showExamples: Boolean) = Unit

    override fun rename(id: Long, name: String) {
        val normalized = normalizedName(name) ?: return
        updateRecord(id) { it.copy(customName = normalized) }
    }

    override fun setRuntime(id: Long, runtime: RuntimeKind): Boolean {
        val env = records.find { it.id == id } ?: return false
        if (!runtime.rootfs || !env.runtime.rootfs || env.runtime == runtime) return false
        when (currentEnvironment(id)?.status) {
            null, EnvironmentStatus.Starting -> return false
            // A running environment stops first — its sessions end before the runtime
            // changes — while an idle one's stay open and launch under the new runtime.
            EnvironmentStatus.Running -> stop(id)
            else -> Unit
        }
        // A failure recorded against the old runtime does not follow the switch.
        synchronized(lock) { startFailures.remove(id) }
        // A profile belongs to one runtime, so a new runtime starts from its default profile.
        updateRecord(id) { it.copy(runtime = runtime, profileId = null) }
        return true
    }

    override fun setProfile(id: Long, profileId: String?) {
        updateRecord(id) { it.copy(profileId = profileId) }
    }

    override fun forgetProfile(profileId: String) {
        records.filter { it.profileId == profileId }.forEach { setProfile(it.id, null) }
    }

    override suspend fun delete(id: Long): Boolean = deleteAll(setOf(id))

    override suspend fun deleteAll(ids: Set<Long>): Boolean {
        val eligible = records.filter { it.id in ids && it.canDelete }
        if (ids.isEmpty() || eligible.size != ids.size) return false
        return deleteMutex.withLock {
            synchronized(lock) { deletingIds += ids }
            sessions.blockEnvironments(ids)
            try {
                deleteEligible(eligible, ids)
            } finally {
                sessions.unblockEnvironments(ids)
                synchronized(lock) { deletingIds -= ids }
                refresh()
            }
        }
    }

    private suspend fun deleteEligible(eligible: List<LinuxEnvironment>, ids: Set<Long>): Boolean {
        // Sessions end and their processes are reaped before any file is touched; a live
        // process could keep writing into the tree while it is removed. chroot additionally
        // needs ruri -U plus an empty mounts table before rm may run.
        for (env in eligible) {
            if (env.runtime == RuntimeKind.Chroot && !runChrootTeardown(env, verify = true)) return false
            val sessionIds = terminals.filter { it.environmentId == env.id }.map { it.id }
            for (sessionId in sessionIds) {
                if (!sessions.closeAndWait(sessionId)) return false
            }
        }
        // The session records go before the files so nothing can re-attach a process mid-delete.
        terminals.removeAll { it.environmentId in ids }
        // Stop installs still writing into these directories and wait for them to drain;
        // the cancelled jobs keep their partial files, which the delete then removes.
        for (env in eligible) {
            if (env.rootfs != null) rootfsInstaller.cancelAndWait(env.id)
        }
        val envById = eligible.associateBy { it.id }
        // Files go first: the records drop only when every directory is really gone, so a
        // failed delete leaves the environment listed and retryable instead of orphaned.
        val deleted = withContext(Dispatchers.IO) {
            // One mounts snapshot guards every su delete below: sessions are closed and
            // installs drained by now, so nothing can still be mounting under these trees.
            val mounts = procMounts()
            var ok = true
            for (id in ids) {
                if (!deleteEnvironmentDir(envById.getValue(id), mounts)) ok = false
            }
            ok
        }
        if (!deleted) return false
        records.removeAll { it.id in ids }
        synchronized(lock) {
            ids.forEach { id ->
                runningSince.remove(id)
                startFailures.remove(id)
                startingIds.remove(id)
                activityState.remove(id)
                storageBytes.remove(id)
            }
        }
        ids.forEach(rootfsInstaller::reset)
        persist()
        return true
    }

    /**
     * Removes one environment's directory. A chroot environment — or one that ran the
     * ownership restore before switching runtimes — can hold root-owned files the app
     * cannot remove, so those go through su's `rm -rf`; everything else uses the shared
     * link-safe delete. Every su delete first proves [mounts] has nothing under the whole
     * directory — not only under rootfs/, since the delete removes all of it and rm -rf
     * through a leftover bind mount deletes the mounted filesystem's contents. An
     * already-gone directory counts as deleted so a retry after a partial batch converges.
     * The result is honest: false keeps the environment's record.
     */
    private suspend fun deleteEnvironmentDir(env: LinuxEnvironment, mounts: String?): Boolean {
        val dir = environmentDir(env)
        if (!dir.exists()) return true
        val mayHoldRootFiles = env.runtime == RuntimeKind.Chroot ||
            File(dir, ChrootOwnership.RESTORED_NAME).exists()
        if (!mayHoldRootFiles) return deleteTree(dir.toPath())
        val spec = ChrootOwnership.deleteSpec(paths, dir.absolutePath) ?: return false
        return mountsAllowDelete(dir.path, mounts) &&
            runLaunchSpec(spec, DELETE_TIMEOUT_MS) && !dir.exists()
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
        // chowns everything it walks, so leftovers are undone and the mounts table verified
        // empty first — chowning through a live bind mount would rewrite that filesystem.
        runChrootTeardown(env, verify = false)
        val rootfsDir = environmentRootfsDir(filesDir, env)
        val mounts = withContext(Dispatchers.IO) { procMounts() }
        if (!mountsAllowDelete(rootfsDir.path, mounts)) {
            failStart(env.id, EnvironmentFailure.RuntimeCheck(RuntimeSupport.RootFailed))
            return false
        }
        val manifest = File(dir, ChrootOwnership.MANIFEST_NAME)
        val entries = try {
            withContext(Dispatchers.IO) {
                if (manifest.isFile) ChrootOwnership.manifestEntries(manifest.readText()) else emptyList()
            }
        } catch (e: Exception) {
            failStart(env.id, EnvironmentFailure.RuntimeCheck(RuntimeSupport.RootFailed))
            return false
        }
        val spec = ChrootOwnership.restoreSpec(
            paths,
            File(dir, ChrootOwnership.SCRIPT_NAME).absolutePath,
        )
        if (spec == null) {
            failStart(env.id, EnvironmentFailure.RuntimeCheck(RuntimeSupport.RootFailed))
            return false
        }
        val restored = withContext(Dispatchers.IO) {
            try {
                dir.mkdirs()
                // The script runs as root on the host; entries that no longer name a
                // plain file inside the rootfs — a session can have replaced one with an
                // absolute link — are dropped here rather than followed there.
                val plan = ChrootOwnership.planRestore(rootfsDir, entries)
                plan.dropped.forEach {
                    Log.w(TAG, "ownership restore skips '${it.path}': not a plain file inside the rootfs")
                }
                File(dir, ChrootOwnership.SCRIPT_NAME).writeText(plan.script)
            } catch (e: Exception) {
                return@withContext false
            }
            if (!runLaunchSpec(spec, RESTORE_TIMEOUT_MS)) return@withContext false
            try {
                File(dir, ChrootOwnership.RESTORED_NAME).writeText("")
            } catch (e: Exception) {
                return@withContext false
            }
            true
        }
        if (!restored) {
            failStart(env.id, EnvironmentFailure.RuntimeCheck(RuntimeSupport.RootFailed))
            return false
        }
        return true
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
        if (id == TERMUX_ENVIRONMENT_ID) {
            termuxLastUsedAt = now
        } else {
            updateRecord(id) { it.copy(lastUsedAt = now) }
        }
    }

    private fun persist() = persistEnvironmentRecords(preferences, records, nextId, recordsFailure)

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
            terminals.removeIf { it.id == existing.id }
            terminals += existing.copy(lastActiveAt = now)
            markUsed(env.id, now)
            return existing.copy(lastActiveAt = now)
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
        return EnvironmentSnapshot(
            buildEnvironments(now),
            terminals.toList(),
            showExamples = false,
            recordsFailure = recordsFailure,
        )
    }

    private fun refresh() {
        _snapshot.value = computeSnapshot()
    }

    private fun buildEnvironments(now: Long): List<LinuxEnvironment> {
        val livePids = sessions.pids()
        val liveEnvIds = terminals.filter { it.id in livePids.keys }.map { it.environmentId }.toSet()
        synchronized(lock) {
            liveEnvIds.forEach { runningSince.putIfAbsent(it, now) }
            (runningSince.keys - liveEnvIds).forEach { runningSince.remove(it) }
            activityState.keys.filterNot(liveEnvIds::contains).forEach(activityState::remove)
        }
        return buildList {
            records.forEach { add(derive(it, liveEnvIds)) }
            if (termuxEnabled) {
                add(
                    derive(
                        newEnvironmentRecord(TERMUX_ENVIRONMENT_ID, Distribution.Termux).copy(
                            runtime = RuntimeKind.Termux,
                            lastUsedAt = termuxLastUsedAt,
                        ),
                        liveEnvIds,
                    ),
                )
            }
        }
    }

    private fun derive(env: LinuxEnvironment, liveEnvIds: Set<Long>): LinuxEnvironment {
        val running = env.id in liveEnvIds
        val (installStatus, installFailure) = if (running) {
            EnvironmentStatus.Running to null
        } else {
            idleStatus(env)
        }
        val startFailure = synchronized(lock) { startFailures[env.id] }
        val starting = synchronized(lock) { env.id in startingIds }
        val (status, failure) = when {
            running -> EnvironmentStatus.Running to null
            starting || installStatus == EnvironmentStatus.Starting -> EnvironmentStatus.Starting to null
            installStatus == EnvironmentStatus.Failed -> EnvironmentStatus.Failed to installFailure
            startFailures.containsKey(env.id) ->
                EnvironmentStatus.Failed to synchronized(lock) { startFailures[env.id] }
            else -> installStatus to null
        }
        val activity = if (running) synchronized(lock) { activityState[env.id] }?.toActivity(totalMemoryBytes) else null
        return env.copy(
            storage = formatBytes(synchronized(lock) { storageBytes[env.id] } ?: 0L),
            status = status,
            failure = failure,
            startedAt = if (running) synchronized(lock) { runningSince[env.id] } else null,
            activity = activity,
        )
    }

    /** Status from the installers when no process is alive; files decide Stopped vs Ready. */
    private fun idleStatus(env: LinuxEnvironment): Pair<EnvironmentStatus, EnvironmentFailure?> {
        if (env.distribution == Distribution.Termux) {
            return when (val install = termux.state.value) {
                TermuxInstaller.State.Installed -> EnvironmentStatus.Ready to null
                is TermuxInstaller.State.Failed -> EnvironmentStatus.Failed to install.reason
                is TermuxInstaller.State.Installing -> EnvironmentStatus.Starting to null
                TermuxInstaller.State.Idle ->
                    if (termux.installed()) EnvironmentStatus.Ready to null else EnvironmentStatus.Stopped to null
            }
        }
        if (env.rootfs != null) {
            return when (val install = rootfsInstaller.stateOf(env.id)) {
                RootfsInstall.Installed -> installedStatus(env)
                is RootfsInstall.Failed -> EnvironmentStatus.Failed to install.reason
                is RootfsInstall.Installing -> EnvironmentStatus.Starting to null
                RootfsInstall.Idle ->
                    if (rootfsInstaller.installed(env)) {
                        installedStatus(env)
                    } else {
                        EnvironmentStatus.Stopped to null
                    }
            }
        }
        return EnvironmentStatus.Stopped to null
    }

    /**
     * Ready once the rootfs is installed — except a chroot environment that still owes its
     * ownership restore reads Stopped instead: "Open terminal" on Ready spawns through
     * SessionHost.transport without start(), so only Start can run the restore first.
     */
    private fun installedStatus(env: LinuxEnvironment): Pair<EnvironmentStatus, EnvironmentFailure?> =
        if (chrootRestorePending(environmentDir(env), env.runtime)) {
            EnvironmentStatus.Stopped to null
        } else {
            EnvironmentStatus.Ready to null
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
            buildMap {
                records.forEach { env -> put(env.id, directorySizeBytes(environmentDir(env))) }
                if (termuxEnabled) {
                    put(TERMUX_ENVIRONMENT_ID, termuxStorageBytes())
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

    /** The Termux environment's files are the app's own prefix dirs, not an environments/<id> one. */
    private fun termuxStorageBytes(): Long =
        listOf("usr", "home", "tcache").sumOf { directorySizeBytes(File(filesDir, it)) }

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
        if (livePids.isEmpty()) return
        val envRoots = terminals.mapNotNull { session ->
            livePids[session.id]?.let { session.environmentId to it }
        }.groupBy({ it.first }, { it.second })
        if (envRoots.isEmpty()) return
        val now = System.currentTimeMillis()
        val table = withContext(Dispatchers.IO) { sampler.processTable() }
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
     * Runs ruri's teardown for a chroot environment. With [verify] the /proc/mounts check must
     * come back empty — delete refuses while mounts remain under the rootfs, the accident
     * doc/runtime.md warns about. Without it (stop) the unmount is best-effort: leftovers are
     * caught again at delete time.
     */
    private suspend fun runChrootTeardown(env: LinuxEnvironment, verify: Boolean): Boolean {
        val rootfs = environmentRootfsDir(filesDir, env).path
        for (step in ChrootLaunch.teardownSteps(paths, rootfs)) {
            when (step) {
                is ChrootTeardownStep.Stop -> {
                    if (!runLaunchSpec(step.spec, TEARDOWN_TIMEOUT_MS)) return false
                }
                is ChrootTeardownStep.VerifyUnmounted -> {
                    if (!verify) continue
                    val mounts = withContext(Dispatchers.IO) { procMounts() }
                    if (!mountsAllowDelete(step.rootfs, mounts)) return false
                }
            }
        }
        return true
    }

    /** Runs a LaunchSpec to completion with a timeout; used for ruri teardown, not sessions. */
    private suspend fun runLaunchSpec(spec: LaunchSpec, timeoutMs: Long): Boolean =
        withContext(Dispatchers.IO) {
            val process = try {
                ProcessBuilder(listOf(spec.executable) + spec.arguments).apply {
                    environment().clear()
                    environment().putAll(spec.environment)
                    directory(File(spec.workingDirectory))
                    val devNull = ProcessBuilder.Redirect.to(File("/dev/null"))
                    redirectOutput(devNull)
                    redirectError(devNull)
                }.start()
            } catch (e: Exception) {
                return@withContext false
            }
            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                process.waitFor(10, TimeUnit.SECONDS)
            }
            !process.isAlive && process.exitValue() == 0
        }

    private companion object {
        const val TAG = "RealEnvironmentBackend"
        const val TERMUX_ENVIRONMENT_ID = 3L
        const val FIRST_SESSION_ID = 1_000_000L
        const val STORAGE_SCAN_MS = 20_000L
        const val ACTIVITY_SAMPLE_MS = 2_000L
        const val TREND_POINTS = 40
        const val TEARDOWN_TIMEOUT_MS = 30_000L
        const val RESTORE_TIMEOUT_MS = 120_000L
        const val DELETE_TIMEOUT_MS = 120_000L
    }
}

/**
 * /proc/mounts as text, or null when it cannot be read. Null is not "no mounts": the caller
 * must refuse the delete, since an unreadable table cannot prove the rootfs is unmounted.
 */
internal fun procMounts(mountsFile: File = File("/proc/mounts")): String? =
    runCatching { mountsFile.readText() }.getOrNull()

/**
 * The delete-time mount verdict over [procMounts]' result: null refuses outright, otherwise
 * [ChrootLaunch.mountsUnder] must come back empty. rm -rf through a leftover bind mount
 * deletes the mounted filesystem's contents — another project lost its whole internal
 * storage to exactly that (doc/runtime.md).
 */
internal fun mountsAllowDelete(rootfs: String, mounts: String?): Boolean =
    mounts != null && ChrootLaunch.mountsUnder(rootfs, mounts).isEmpty()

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
 * Total bytes under [root], without following symlinks — the same rule the documents provider
 * uses for deletes, so a link inside can never count (or later delete) outside files.
 */
internal fun directorySizeBytes(root: File): Long {
    if (!root.exists()) return 0
    var total = 0L
    val pending = ArrayDeque<File>()
    pending.add(root)
    while (pending.isNotEmpty()) {
        val file = pending.removeLast()
        if (file.isSymbolicLink()) {
            // File.length() follows the link; a link counts its own bytes, never the target's.
            total += linkSize(file)
        } else if (file.isDirectory) {
            file.listFiles()?.forEach(pending::add)
        } else {
            total += file.length()
        }
    }
    return total
}

private fun File.isSymbolicLink(): Boolean =
    runCatching { java.nio.file.Files.isSymbolicLink(toPath()) }.getOrDefault(false)

private fun linkSize(file: File): Long =
    // A link's own size is the byte length of the path it points at.
    runCatching {
        java.nio.file.Files.readSymbolicLink(file.toPath()).toString()
            .toByteArray(Charsets.UTF_8).size.toLong()
    }.getOrDefault(0L)
