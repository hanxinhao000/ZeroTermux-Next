package dev.zerotermux.terminal.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.data.EnvironmentListing
import dev.zerotermux.environment.data.TermuxStorageRequests
import kotlin.concurrent.thread

/** The official `TERMUX_ACTIVITY.ACTION_RELOAD_STYLE` and its extra, with the package part replaced. */
internal const val ACTION_RELOAD_STYLE = "dev.zerotermux.app.reload_style"
internal const val EXTRA_RELOAD_STYLE = "dev.zerotermux.app.reload_style"

/** The official `ACTION_REQUEST_PERMISSIONS`: the storage request without a reload. */
internal const val ACTION_REQUEST_STORAGE_PERMISSIONS = "dev.zerotermux.app.request_storage_permissions"

/** The `reload_style` extra value `termux-setup-storage` sends. */
private const val EXTRA_VALUE_STORAGE = "storage"

/**
 * `termux-reload-settings`, Termux:Styling and `termux-setup-storage` all end here, the way they
 * end at `TermuxActivity`'s receiver in official Termux. Not exported: they send from inside an
 * environment (the app's own uid, or root) or from the plugins that share the app's uid, and
 * nothing else has a reason to make the app open a permission screen.
 *
 * With the `storage` extra (or the request action) the broadcast asks for `~/storage` to be set
 * up; anything else, extras like `colors` or `font` included, reloads the style files, exactly as
 * official treats every other extra.
 */
internal class TermuxReloadReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val storage = intent.action == ACTION_REQUEST_STORAGE_PERMISSIONS ||
            (intent.action == ACTION_RELOAD_STYLE && intent.getStringExtra(EXTRA_RELOAD_STYLE) == EXTRA_VALUE_STORAGE)
        if (!storage) {
            if (intent.action == ACTION_RELOAD_STYLE) TermuxStyleReloads.reload()
            return
        }
        // The backend may still have to be created; keep that off the main thread.
        val pending = goAsync()
        thread(name = "termux-storage-request") {
            try {
                val environments = EnvironmentListing.backend(context.applicationContext).snapshot.value.environments
                reloadTargetEnvironment(environments)?.let { TermuxStorageRequests.request(it) }
            } finally {
                pending.finish()
            }
        }
    }
}

/**
 * The Termux environment an outside broadcast acts on: the one with the most recent terminal
 * activity, or the first one created when none has any (doc/runtime.md, "Termux style files").
 * Null when there is no Termux environment.
 */
internal fun reloadTargetEnvironment(environments: List<LinuxEnvironment>): Long? {
    val termux = environments.filter { it.runtime == RuntimeKind.Termux }
    return termux.maxByOrNull { it.lastUsedAt ?: Long.MIN_VALUE }
        ?.takeIf { it.lastUsedAt != null }?.id
        ?: termux.minByOrNull { it.id }?.id
}
