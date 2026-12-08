package dev.zerotermux.app

import android.content.Context
import android.content.Intent
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import dev.zerotermux.MainActivity
import dev.zerotermux.R
import dev.zerotermux.common.plainText
import dev.zerotermux.environment.EnvironmentSnapshot
import dev.zerotermux.environment.label
import dev.zerotermux.ssh.SshHost

/** What a launcher shortcut (long press on the app icon) asks the app to do. */
internal enum class ShortcutAction(val action: String) {
    Continue("dev.zerotermux.action.CONTINUE"),
    NewSession("dev.zerotermux.action.NEW_SESSION"),
    Ssh("dev.zerotermux.action.SSH"),
    Plugins("dev.zerotermux.action.PLUGINS"),
    Repair("dev.zerotermux.action.REPAIR");

    companion object {
        fun from(intent: Intent?): ShortcutAction? = entries.firstOrNull { it.action == intent?.action }
    }
}

/**
 * Publishes the dynamic shortcuts from the current state, so each one names what it opens:
 * the last session, a new session in that environment, the last SSH host and the plugin market.
 * Repair is a static shortcut in res/xml/shortcuts.xml.
 */
internal fun publishAppShortcuts(context: Context, snapshot: EnvironmentSnapshot, sshHosts: List<SshHost>) {
    val latest = snapshot.latest
    val latestEnvironment = snapshot.environments.find { it.id == latest?.environmentId }
    val environmentName = latestEnvironment?.let { it.customName ?: context.getString(it.distribution.label) }
    val lastHost = sshHosts.filter { it.lastConnectedAt != null }.maxByOrNull { it.lastConnectedAt!! }
        ?: sshHosts.firstOrNull()

    fun shortcut(action: ShortcutAction, short: String, long: String, icon: Int) =
        ShortcutInfoCompat.Builder(context, action.name)
            .setShortLabel(short)
            .setLongLabel(long)
            .setIcon(IconCompat.createWithResource(context, icon))
            .setIntent(Intent(action.action).setClass(context, MainActivity::class.java))
            .build()

    val shortcuts = buildList {
        if (environmentName != null) {
            add(shortcut(
                ShortcutAction.Continue,
                context.getString(R.string.shortcut_continue),
                context.getString(R.string.continue_using, environmentName).plainText(),
                R.drawable.shortcut_history,
            ))
            add(shortcut(
                ShortcutAction.NewSession,
                context.getString(R.string.new_session),
                context.getString(R.string.shortcut_new_session_in, environmentName),
                R.drawable.shortcut_terminal,
            ))
        }
        if (lastHost != null) {
            add(shortcut(
                ShortcutAction.Ssh,
                context.getString(R.string.shortcut_ssh),
                context.getString(R.string.shortcut_connect_to, lastHost.name),
                R.drawable.shortcut_server,
            ))
        } else {
            add(shortcut(
                ShortcutAction.Ssh,
                context.getString(R.string.shortcut_ssh),
                context.getString(R.string.add_ssh_host),
                R.drawable.shortcut_add,
            ))
        }
        add(shortcut(
            ShortcutAction.Plugins,
            context.getString(R.string.plugin_market),
            context.getString(R.string.plugin_market),
            R.drawable.shortcut_plugins,
        ))
    }
    ShortcutManagerCompat.setDynamicShortcuts(context, shortcuts)
}
