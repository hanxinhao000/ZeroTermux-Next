package dev.zerotermux.terminal.data

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.environment.data.ExportGate
import dev.zerotermux.environment.data.ImportSessionGuard
import dev.zerotermux.environment.data.canReadSharedStorage
import dev.zerotermux.environment.data.detectRootManager
import dev.zerotermux.environment.data.environmentFilesPresent
import dev.zerotermux.environment.data.environmentLaunchSpec
import dev.zerotermux.runtime.data.findSuPath
import dev.zerotermux.runtime.data.runtimePaths
import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.runtime.RuntimePaths
import dev.zerotermux.terminal.ObservableTransport
import dev.zerotermux.terminal.TerminalSize
import dev.zerotermux.terminal.TerminalTransport
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Owns the real [PtyProcess] behind every terminal session whose environment files are on
 * this device (doc/runtime.md, "Runtime engine"). One process-wide instance lives in
 * [RealSessions]; [TerminalSessionService] keeps the process — and with it every child —
 * alive while the count is non-zero.
 *
 * A session gets its process on first [transport] call and keeps it until [close] or
 * [retain] drops it; the process's own exit only marks the transport ended, the record
 * stays so the tab can show it. Environments without real files return null and the caller
 * attaches an already-ended transport — the boundary is the files on disk, not a flag.
 */
internal class SessionHost(context: Context) : ImportSessionGuard {

    private val appContext = context.applicationContext
    private val paths: RuntimePaths = runtimePaths(appContext)
    // su is re-resolved per launch, not taken from the cached paths: KernelSU's su
    // appears only for authorized uids and that answer can change while the app runs.
    private fun suPaths(): RuntimePaths = paths.copy(suPath = findSuPath())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    var onSessionOpened: ((sessionId: Long, environmentId: Long) -> Unit)? = null

    @Volatile
    var onSessionClosed: ((sessionId: Long) -> Unit)? = null
    private val sessions = mutableMapOf<Long, TerminalTransport>()
    /** Sessions whose process is still alive; an exited one keeps its tab but not the service. */
    private val live = mutableMapOf<Long, PtyProcess>()
    /** The environment each live process belongs to; file-replacing jobs read it first. */
    private val liveEnvironments = mutableMapOf<Long, Long>()
    /** Environment ids being deleted; no new process may spawn for them mid-delete. */
    private val blockedEnvironments = mutableSetOf<Long>()
    /**
     * Launch specs a caller pinned to a session before its first attach — plugin `run:
     * session` scripts and one-off commands. An override lives until the session's process
     * ends or the session closes, then [SessionOverride.onEnd] runs (deleting the request
     * file a plugin session carried).
     */
    private val overrides = mutableMapOf<Long, SessionOverride>()
    private val _runningCount = MutableStateFlow(0)
    /** Bumped whenever a process starts or exits; the environment backend re-reads run stats on it. */
    private val _changes = MutableStateFlow(0L)

    /** Live pty count; the service turns it into the foreground notification and its lifetime. */
    val runningCount: StateFlow<Int> = _runningCount

    /** Increases on every spawn and exit; collectors re-derive which environments are running. */
    val changes: StateFlow<Long> = _changes

    /** Live process ids by session id, for /proc run stats. */
    @Synchronized
    fun pids(): Map<Long, Int> =
        live.mapValues { it.value.pid }

    /** The exit status the session's process reported, or null while it still runs. */
    @Synchronized
    fun exitCode(sessionId: Long): Int? = sessions[sessionId]?.exitStatus?.value

    /** A retained tab whose shell has stopped, including one stopped before its first attach. */
    @Synchronized
    fun isStopped(sessionId: Long): Boolean =
        sessionId in sessions && (sessionId !in live || exitCode(sessionId) != null)

    /** Pins [override]'s spec to [sessionId]; it applies to the session's first launch. */
    @Synchronized
    fun setOverride(sessionId: Long, override: SessionOverride) {
        overrides[sessionId] = override
    }

    /**
     * Starts the session's process without handing out the transport — the environment
     * backend's "start" path, which must have a real process before it may say Running.
     * An exited process is replaced by a fresh one. False when the environment has no files
     * or the launch itself failed.
     */
    @Synchronized
    fun ensure(
        session: TerminalSession,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        onLaunchFailure: (String?, Exception) -> Unit,
    ): Boolean {
        if (environment.id in blockedEnvironments) return false
        // An export is packing the rootfs; spawning now would write into the
        // tree tar is reading — for chroot, mount it mid-pack and leak the
        // mounted content into the package.
        if (ExportGate.exporting(environment.id)) return false
        val existing = sessions[session.id]
        if (existing != null) {
            if (!isStopped(session.id)) return true
            stop(session.id)
        }
        if (!environmentFilesPresent(appContext.filesDir, environment)) return false
        // Building the spec writes the session's DNS and /proc stand-ins, so it fails like a
        // spawn — the backend turns false into the environment's failed state, not a crash.
        val spec = try {
            launchSpec(session, environment, profile)
        } catch (e: IOException) {
            Log.w(TAG, "launch spec for session ${session.id} failed", e)
            onLaunchFailure(null, e)
            return false
        } ?: return false
        val process = try {
            PtyProcess.start(spec, TerminalSize(INITIAL_COLUMNS, INITIAL_ROWS))
        } catch (e: IOException) {
            onLaunchFailure(spec.executable, e)
            return false
        }
        register(session.id, process, environment.id)
        return true
    }

    /**
     * The session's real transport, created on first call; null when the environment has no
     * files on this device. A launch that fails still returns a transport — one that reports
     * the exit at once, so the tab shows the session ended instead of pretending to run.
     */
    @Synchronized
    fun transport(
        session: TerminalSession,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
    ): TerminalTransport? {
        if (environment.id in blockedEnvironments) return FailedTransport
        // Same export gate as ensure(): an attach during a pack gets an ended
        // transport rather than a process writing into tar's walk.
        if (ExportGate.exporting(environment.id)) return FailedTransport
        sessions[session.id]?.let { return it }
        if (!environmentFilesPresent(appContext.filesDir, environment)) return null
        // Building the spec writes the session's DNS and /proc stand-ins, so it fails like a spawn.
        val process = try {
            val spec = launchSpec(session, environment, profile) ?: return null
            PtyProcess.start(spec, TerminalSize(INITIAL_COLUMNS, INITIAL_ROWS))
        } catch (e: Exception) {
            Log.w(TAG, "session ${session.id} could not start its process", e)
            return FailedTransport
        }
        register(session.id, process, environment.id)
        return process
    }

    /**
     * The session's transport as the fan-out sees it — the same object the workspace wraps
     * — for attaching observers; null when the session never spawned a real process. An
     * ended session still answers, so a late observer can read its final screen.
     */
    @Synchronized
    fun transport(sessionId: Long): ObservableTransport? = sessions[sessionId] as? ObservableTransport

    /** Books a fresh process as the session's live one and arms its exit watcher. */
    private fun register(sessionId: Long, process: PtyProcess, environmentId: Long) {
        sessions[sessionId] = process
        live[sessionId] = process
        liveEnvironments[sessionId] = environmentId
        _runningCount.value = live.size
        _changes.value++
        // The service exists exactly while a live process does; it stops itself at zero.
        ContextCompat.startForegroundService(
            appContext,
            Intent(appContext, TerminalSessionService::class.java),
        )
        scope.launch {
            process.exitStatus.first { it != null }
            synchronized(this@SessionHost) {
                if (live[sessionId] === process) markStopped(sessionId)
            }
        }
        onSessionOpened?.invoke(sessionId, environmentId)
    }

    /** Ends the shell and keeps its transport so opening the old tab cannot spawn a shell. */
    @Synchronized
    fun stop(sessionId: Long) {
        sessions.getOrPut(sessionId) { FailedTransport }.close()
        markStopped(sessionId)
    }

    /** Ends the session's process, if it has one; the tab may already be gone. */
    @Synchronized
    fun close(sessionId: Long) {
        detach(sessionId)?.close()
        onSessionClosed?.invoke(sessionId)
    }

    /**
     * Ends the session's process and suspends until it has been reaped, so a caller about to
     * delete the environment's files knows nothing still writes into them. False when the
     * process did not exit within [EXIT_WAIT_MS].
     */
    suspend fun closeAndWait(sessionId: Long): Boolean {
        val process = synchronized(this) { detach(sessionId) } ?: return true
        process.close()
        return withTimeoutOrNull(EXIT_WAIT_MS) {
            process.exitStatus.first { it != null }
            true
        } ?: false
    }

    /** Marks [ids] as being deleted: transports and ensures refuse them until [unblockEnvironments]. */
    @Synchronized
    override fun blockEnvironments(ids: Set<Long>) {
        blockedEnvironments += ids
    }

    @Synchronized
    override fun unblockEnvironments(ids: Set<Long>) {
        blockedEnvironments -= ids
    }

    /** Environment ids with a live session process; a restore checks it before replacing files. */
    @Synchronized
    override fun liveEnvironmentIds(): Set<Long> = liveEnvironments.values.toSet()

    /** Removes the session's process bookkeeping without closing it; the caller holds the lock. */
    private fun detach(sessionId: Long): TerminalTransport? {
        val process = sessions.remove(sessionId) ?: return null
        markStopped(sessionId)
        return process
    }

    private fun markStopped(sessionId: Long) {
        overrides.remove(sessionId)?.onEnd?.invoke()
        liveEnvironments.remove(sessionId)
        if (live.remove(sessionId) != null) {
            _runningCount.value = live.size
            _changes.value++
        }
    }

    /** Keeps only the sessions in [ids]; the rest end their processes. */
    @Synchronized
    fun retain(ids: Set<Long>) {
        val stale = sessions.keys.filterNot(ids::contains)
        stale.forEach { close(it) }
    }

    /**
     * Reconciles the live processes with the session lists the app shows: a session in
     * [sessions] keeps its process only while its environment's files are on the device.
     */
    fun retainForSessions(
        sessions: List<TerminalSession>,
        environments: List<LinuxEnvironment>,
    ) = retain(realSessionIds(sessions, environments, appContext.filesDir))

    /** Drops every process — the service calls this only if it is being torn down. */
    @Synchronized
    fun closeAll() {
        sessions.keys.toList().forEach(::close)
    }

    /**
     * The LaunchSpec for [session]: its pinned [SessionOverride] when one was registered,
     * otherwise the environment's normal session launch. Null for runtimes that cannot
     * open a session.
     */
    private fun launchSpec(
        session: TerminalSession,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
    ): LaunchSpec? = synchronized(this) {
        overrides[session.id]?.spec
    } ?: environmentLaunchSpec(
        appContext.filesDir,
        suPaths(),
        environment,
        profile,
        sharedStorageReadable = canReadSharedStorage(appContext),
        rootManager = detectRootManager(appContext),
    )

    private companion object {
        const val TAG = "SessionHost"
        // The surface reports the real size right after attach; these only cover the gap.
        const val INITIAL_COLUMNS = 80
        const val INITIAL_ROWS = 24
        const val EXIT_WAIT_MS = 10_000L
    }
}

/**
 * A transport for a session whose process could not start: no output, writes dropped, and
 * the exit status already set so the workspace marks the tab ended at once.
 */
private object FailedTransport : TerminalTransport {
    override val output = emptyFlow<ByteArray>()
    private val status = MutableStateFlow<Int?>(1)
    override val exitStatus: StateFlow<Int?> = status
    override suspend fun write(bytes: ByteArray) = Unit
    override fun resize(size: TerminalSize) = Unit
    override fun close() = Unit
}

/**
 * The session ids that must keep a live process: every session in [sessions] whose
 * environment is in [environments] and really has its files on the device under [filesDir].
 * A session whose environment is missing from the list ends its process.
 */
internal fun realSessionIds(
    sessions: List<TerminalSession>,
    environments: List<LinuxEnvironment>,
    filesDir: File,
): Set<Long> {
    return sessions.mapNotNull { session ->
        environments.find { it.id == session.environmentId }
            ?.takeIf { environmentFilesPresent(filesDir, it) }
            ?.let { session.id }
    }.toSet()
}

/**
 * The process-wide [SessionHost]; the app attaches transports through it and the service
 * reads [SessionHost.runningCount] for its notification. Created on first use and kept for
 * the process's life, like [dev.zerotermux.environment.data.EnvironmentListing].
 */
internal object RealSessions {
    @Volatile
    private var instance: SessionHost? = null

    fun host(context: Context): SessionHost = instance ?: synchronized(this) {
        instance ?: SessionHost(context.applicationContext).also { instance = it }
    }

    /** A transport that reports the session ended at once, for environments that cannot run. */
    fun endedTransport(): TerminalTransport = FailedTransport
}

/**
 * A launch pinned to one session before its first attach: [spec] replaces the environment's
 * own session launch, and [onEnd] runs once when the session's process exits or the session
 * closes — the plugin session's request-file cleanup hangs here.
 */
internal class SessionOverride(
    val spec: LaunchSpec,
    val onEnd: (() -> Unit)? = null,
)
