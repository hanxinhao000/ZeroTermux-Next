package io.zerotermux.next.terminal.data

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import io.zerotermux.next.environment.LinuxEnvironment
import io.zerotermux.next.environment.RuntimeKind
import io.zerotermux.next.environment.RuntimeProfile
import io.zerotermux.next.environment.TerminalSession
import io.zerotermux.next.environment.data.environmentFilesPresent
import io.zerotermux.next.environment.data.environmentRootfsDir
import io.zerotermux.next.environment.data.rootfsShell
import io.zerotermux.next.environment.data.sessionDnsContent
import io.zerotermux.next.environment.data.sessionLaunch
import io.zerotermux.next.environment.data.termuxShell
import io.zerotermux.next.runtime.data.ChrootLaunch
import io.zerotermux.next.runtime.data.runtimePaths
import io.zerotermux.next.runtime.LaunchSpec
import io.zerotermux.next.runtime.RuntimePaths
import io.zerotermux.next.terminal.TerminalTransport
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Owns the real [PtyProcess] behind every terminal session whose environment files are on
 * this device (doc/runtime.md, "Runtime engine"). One process-wide instance lives in
 * [RealSessions]; [TerminalSessionService] keeps the process — and with it every child —
 * alive while the count is non-zero.
 *
 * A session gets its process on first [transport] call and keeps it until [close] or
 * [retain] drops it; the process's own exit only marks the transport ended, the record
 * stays so the tab can show it. Environments without real files return null and the caller
 * attaches the mock shell instead — the boundary is the files on disk, not a flag.
 */
internal class SessionHost(context: Context) {

    private val appContext = context.applicationContext
    private val paths: RuntimePaths = runtimePaths(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val sessions = mutableMapOf<Long, PtyProcess>()
    /** Sessions whose process is still alive; an exited one keeps its tab but not the service. */
    private val live = mutableSetOf<Long>()
    private val _runningCount = MutableStateFlow(0)

    /** Live pty count; the service turns it into the foreground notification and its lifetime. */
    val runningCount: StateFlow<Int> = _runningCount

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
        sessions[session.id]?.let { return it }
        if (!environmentFilesPresent(appContext.filesDir, environment)) return null
        val spec = launchSpec(environment, profile) ?: return null
        val process = try {
            PtyProcess.start(spec, INITIAL_COLUMNS, INITIAL_ROWS)
        } catch (e: Exception) {
            return FailedTransport()
        }
        sessions[session.id] = process
        live += session.id
        _runningCount.value = live.size
        // The service exists exactly while a live process does; it stops itself at zero.
        ContextCompat.startForegroundService(
            appContext,
            Intent(appContext, TerminalSessionService::class.java),
        )
        scope.launch {
            process.exitStatus.first { it != null }
            synchronized(this@SessionHost) {
                live -= session.id
                _runningCount.value = live.size
            }
        }
        return process
    }

    /** Ends the session's process, if it has one; the tab may already be gone. */
    @Synchronized
    fun close(sessionId: Long) {
        val process = sessions.remove(sessionId) ?: return
        live -= sessionId
        _runningCount.value = live.size
        process.close()
    }

    /** Keeps only the sessions in [ids]; the rest end their processes. */
    @Synchronized
    fun retain(ids: Set<Long>) {
        val stale = sessions.keys.filterNot(ids::contains)
        stale.forEach { close(it) }
    }

    /** Drops every process — the service calls this only if it is being torn down. */
    @Synchronized
    fun closeAll() {
        sessions.keys.toList().forEach(::close)
    }

    /** The LaunchSpec for [environment]; null for runtimes that cannot open a session. */
    private fun launchSpec(environment: LinuxEnvironment, profile: RuntimeProfile?): LaunchSpec? =
        when (environment.runtime) {
            RuntimeKind.Termux -> sessionLaunch(
                environment, null, paths,
                rootfsDir = "", homeDir = "/",
                shell = termuxShell(appContext.filesDir),
            )
            RuntimeKind.PRoot, RuntimeKind.ChrootNg, RuntimeKind.Chroot -> {
                val rootfs = environmentRootfsDir(appContext.filesDir, environment)
                // The profile's DNS list must land in resolv.conf before the launch binds it.
                runCatching {
                    profile?.let { sessionDnsContent(it) }?.let { content ->
                        File(ChrootLaunch.resolvConfPath(rootfs.path))
                            .apply { parentFile?.mkdirs() }
                            .writeText(content)
                    }
                }
                sessionLaunch(
                    environment, profile, paths,
                    rootfsDir = rootfs.path,
                    homeDir = if (profile?.fakeRoot == false) "/" else "/root",
                    shell = rootfsShell(rootfs),
                )
            }
            RuntimeKind.Avf -> null
        }

    private companion object {
        // The surface reports the real size right after attach; these only cover the gap.
        const val INITIAL_COLUMNS = 80
        const val INITIAL_ROWS = 24
    }
}

/**
 * A transport for a session whose process could not start: no output, writes dropped, and
 * the exit status already set so the workspace marks the tab ended at once.
 */
private class FailedTransport : TerminalTransport {
    override val output = emptyFlow<ByteArray>()
    private val status = MutableStateFlow<Int?>(1)
    override val exitStatus: StateFlow<Int?> = status
    override suspend fun write(bytes: ByteArray) = Unit
    override fun resize(columns: Int, rows: Int) = Unit
    override fun close() = Unit
}

/**
 * The process-wide [SessionHost]; the app attaches transports through it and the service
 * reads [SessionHost.runningCount] for its notification. Created on first use and kept for
 * the process's life, like [io.zerotermux.next.environment.data.EnvironmentListing].
 */
internal object RealSessions {
    @Volatile
    private var instance: SessionHost? = null

    fun host(context: Context): SessionHost = instance ?: synchronized(this) {
        instance ?: SessionHost(context.applicationContext).also { instance = it }
    }

    /** The session's real transport, or null when its environment has no files on this device. */
    fun transport(
        context: Context,
        session: TerminalSession,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
    ): TerminalTransport? = host(context).transport(session, environment, profile)

    /** Ends the session's process; called when its tab closes. */
    fun close(context: Context, sessionId: Long) = host(context).close(sessionId)

    /** Ends the processes of sessions no longer open; the rest keep running. */
    fun retain(context: Context, sessionIds: Set<Long>) = host(context).retain(sessionIds)
}
