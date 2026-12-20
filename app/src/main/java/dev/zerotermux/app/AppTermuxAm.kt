package dev.zerotermux.app

import android.content.Context
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.terminal.data.RealSessions
import dev.zerotermux.terminal.data.TermuxAmSockets
import dev.zerotermux.termux.TermuxPackageMapping

/**
 * Brings up the termux-am socket of a Termux environment before its first command runs: a
 * session, a RUN_COMMAND or a boot script's background task may use `termux-api` or `termux-open`
 * at once, and they reach the app through that socket. The socket maps the official package names
 * of its commands to this app's ([TermuxPackageMapping]); the terminal package cannot depend on
 * that mapping, so the wiring lives here, at the top of the dependency order, and is started with
 * the process ([ZeroTermuxApplication]): the process may have been started by a service and never
 * show an activity.
 */
internal object AppTermuxAm {
    private var started = false

    @Synchronized
    fun ensureStarted(context: Context) {
        if (started) return
        started = true
        val app = context.applicationContext
        RealSessions.host(app).onEnvironmentActive = { environment ->
            if (environment.runtime == RuntimeKind.Termux) {
                TermuxAmSockets.ensure(app, app.filesDir, environment.id, TermuxPackageMapping::amArguments)
            }
        }
    }
}
