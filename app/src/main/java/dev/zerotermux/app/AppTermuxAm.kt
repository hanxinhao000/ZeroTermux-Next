package dev.zerotermux.app

import android.content.Context
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.data.EnvironmentListing
import dev.zerotermux.terminal.data.RealSessions
import dev.zerotermux.terminal.data.TermuxAmSockets
import dev.zerotermux.termux.TermuxPackageMapping
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Keeps the termux-am socket of every Termux environment with a running session up. The socket
 * maps the official package names of its commands to this app's ([TermuxPackageMapping]); the
 * terminal package cannot depend on that mapping, so the wiring lives here, at the top of the
 * dependency order. The session host's change counter bumps when a process starts, which is
 * when a new environment may need its socket.
 */
internal object AppTermuxAm {
    private var started = false

    @Synchronized
    fun ensureStarted(context: Context) {
        if (started) return
        started = true
        val app = context.applicationContext
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        scope.launch {
            RealSessions.host(app).changes.collect {
                val host = RealSessions.host(app)
                val termux = EnvironmentListing.backend(app).snapshot.value.environments
                    .filter { it.runtime == RuntimeKind.Termux }
                    .map { it.id }
                    .toSet()
                host.liveSessions().values.toSet().filter { it in termux }.forEach { id ->
                    TermuxAmSockets.ensure(app, app.filesDir, id, TermuxPackageMapping::amArguments)
                }
            }
        }
    }
}
