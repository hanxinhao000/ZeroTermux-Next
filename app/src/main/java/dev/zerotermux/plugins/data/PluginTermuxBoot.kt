package dev.zerotermux.plugins.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import dev.zerotermux.environment.TermuxFileIntents
import dev.zerotermux.environment.data.defaultTermuxEnvironmentDir
import dev.zerotermux.plugins.TermuxScriptDirectory

/**
 * Runs the scripts of `~/.termux/boot/` in the default Termux environment when the Boot plugin
 * reports that the device has booted. The plugin sends [TermuxFileIntents.BOOT_SCRIPTS_ACTION]
 * explicitly; the signature permission keeps other apps out. Each script goes to the terminal
 * service as a background execution, the way the official Termux:Boot starts it.
 */
internal class PluginTermuxBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TermuxFileIntents.BOOT_SCRIPTS_ACTION) return
        val environment = defaultTermuxEnvironmentDir(context.applicationContext) ?: return
        for (script in listTermuxScripts(environment, TermuxScriptDirectory.Boot)) {
            val file = resolveTermuxScript(environment, TermuxScriptDirectory.Boot, script.name) ?: continue
            // Boot scripts run by path, so the file needs execute permission, as the official
            // Termux:Boot sets it before it starts them.
            file.setReadable(true)
            file.setExecutable(true)
            context.startForegroundService(executeIntent(context, bootScriptGuestPath(script.name)))
        }
    }
}

/** The guest path of one boot script, the path the terminal service executes. */
internal fun bootScriptGuestPath(name: String): String =
    "${guestDirectory(TermuxScriptDirectory.Boot)}/$name"

/**
 * The execute request of the terminal service for one script: the same action, data scheme
 * and background flag the official Termux:Boot sends. The service side is the terminal
 * service's execute handler (TP-SERVICE); its names are [SERVICE_ACTION], [FILE_SCHEME] and
 * [EXTRA_BACKGROUND].
 */
internal fun executeIntent(context: Context, guestPath: String): Intent =
    Intent(SERVICE_ACTION, Uri.Builder().scheme(FILE_SCHEME).path(guestPath).build())
        .setClassName(context.packageName, SERVICE_CLASS)
        .putExtra(EXTRA_BACKGROUND, true)

private const val SERVICE_ACTION = "dev.zerotermux.service_execute"
private const val FILE_SCHEME = "dev.zerotermux.file"
private const val EXTRA_BACKGROUND = "dev.zerotermux.execute.background"
private const val SERVICE_CLASS = "dev.zerotermux.terminal.data.TerminalSessionService"
