package dev.zerotermux.app

import android.content.Context
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.environment.data.EnvironmentListing
import dev.zerotermux.environment.data.RuntimeProfiles
import dev.zerotermux.environment.data.RealEnvironmentBackend
import dev.zerotermux.environment.profileFor
import dev.zerotermux.remote.RemoteBackend
import dev.zerotermux.remote.RemoteObserverEnd
import dev.zerotermux.remote.RemoteSession
import dev.zerotermux.remote.RemoteTerminalObserver
import dev.zerotermux.remote.RemoteTerminalSize
import dev.zerotermux.plugins.region.RegionCallOrigin
import dev.zerotermux.terminal.ObservableTransport
import dev.zerotermux.terminal.SessionObserver
import dev.zerotermux.terminal.SessionObserverEnd
import dev.zerotermux.terminal.TerminalSize
import dev.zerotermux.terminal.data.RealSessions
import dev.zerotermux.terminal.data.SessionHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * The app's [RemoteBackend]: the remote request handler's view of terminal sessions, read
 * off the one [RealEnvironmentBackend] snapshot the UI also shows, and terminal observers
 * attached through [SessionHost], the same fan-out the app surface reads. Environment and
 * session operations the web page needs run through the MCP tool catalog instead.
 *
 * Attaching works like the terminal page's own attach: a session record without a live
 * process (created through a tool call or never opened) spawns its pty on first attach, and
 * environments that cannot run a process answer null, which the handler reports as
 * `session.unavailable`.
 */
internal class AppRemoteBackend(
    private val context: Context,
    private val backend: RealEnvironmentBackend,
    private val sessions: SessionHost,
    private val observerScope: CoroutineScope,
) : RemoteBackend {

    private val appContext = context.applicationContext

    override fun sessions(): List<RemoteSession> =
        backend.snapshot.value.terminals.map { it.toRemote() }

    override fun attachTerminal(sessionId: Long): RemoteTerminalObserver? {
        sessions.transport(sessionId)?.attachObserver()?.let {
            return RemoteSessionObserver(it, observerScope, sessionId, sessions)
        }
        // No live transport yet: the record exists but its process was never spawned —
        // the API creates records only, and the terminal page spawns on attach too.
        val snapshot = backend.snapshot.value
        val session = snapshot.terminals.firstOrNull { it.id == sessionId } ?: return null
        val environment = snapshot.environments.firstOrNull { it.id == session.environmentId }
            ?: return null
        val profile = RuntimeProfiles.store(appContext)
            .profiles.value.profileFor(environment)
        // Opening from the web page is the person's own open: it goes through session.open@1.
        // The HTTP route waits on its own thread, as it did for the spawn itself.
        val transport = runBlocking(Dispatchers.IO) {
            sessions.open(session, environment, profile, RegionCallOrigin.Remote)
        } as? ObservableTransport ?: return null
        return RemoteSessionObserver(transport.attachObserver(), observerScope, sessionId, sessions)
    }

    private fun TerminalSession.toRemote(): RemoteSession = RemoteSession(
        id = id,
        environmentId = environmentId,
        number = number,
        directory = directory,
        title = title,
        lastCommand = lastCommand,
        lastActiveAt = lastActiveAt,
        runningProgram = runningProgram,
        exitCode = exitCode,
    )

    /**
     * A [SessionObserver] as the remote package sees it: the enum and size mappings are
     * the only translation — everything else is already the remote shape. The derived
     * flows are `stateIn`'d on the process-wide observer scope so they outlive any one
     * request while the observer lives.
     */
    private class RemoteSessionObserver(
        private val observer: SessionObserver,
        scope: CoroutineScope,
        private val sessionId: Long,
        private val sessions: SessionHost,
    ) : RemoteTerminalObserver {
        override val snapshot: ByteArray get() = observer.snapshot
        override val snapshotComplete: Boolean get() = observer.snapshotComplete
        override val output get() = observer.output
        override val exitStatus get() = observer.exitStatus

        override val endReason: StateFlow<RemoteObserverEnd?> = observer.endReason
            .map { it?.toRemote() }
            .stateIn(scope, SharingStarted.Eagerly, observer.endReason.value?.toRemote())

        override val sessionSize: StateFlow<RemoteTerminalSize?> = observer.sessionSize
            .map { it?.let { size -> RemoteTerminalSize(size.columns, size.rows) } }
            .stateIn(
                scope,
                SharingStarted.Eagerly,
                observer.sessionSize.value?.let { RemoteTerminalSize(it.columns, it.rows) },
            )

        /**
         * Typing on the web page is the person's: it passes the session's input links like the
         * app's own keyboard (plan, P1-1 review point 8), in one queue with it.
         */
        override suspend fun write(bytes: ByteArray) {
            val streams = sessions.streams(sessionId)
            if (streams != null && streams.interceptsInput()) {
                streams.submitInput(bytes, RegionCallOrigin.Remote) { settled -> observer.write(settled) }
            } else {
                observer.write(bytes)
            }
        }

        override fun resize(size: RemoteTerminalSize) =
            observer.resize(TerminalSize(size.columns, size.rows))

        override fun close() = observer.close()

        private fun SessionObserverEnd.toRemote(): RemoteObserverEnd = when (this) {
            SessionObserverEnd.SessionEnded -> RemoteObserverEnd.SessionEnded
            SessionObserverEnd.Overflowed -> RemoteObserverEnd.Overflowed
            SessionObserverEnd.Detached -> RemoteObserverEnd.Detached
        }
    }

    companion object {
        /** The one remote backend of the process, over the app's shared environment backend. */
        fun create(context: Context): AppRemoteBackend {
            val app = context.applicationContext
            return AppRemoteBackend(
                context = app,
                backend = EnvironmentListing.backend(app),
                sessions = RealSessions.host(app),
                observerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            )
        }
    }
}
