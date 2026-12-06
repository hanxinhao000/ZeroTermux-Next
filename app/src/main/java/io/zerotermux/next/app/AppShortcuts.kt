package io.zerotermux.next.app

import android.content.Context
import android.content.Intent
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import io.zerotermux.next.MainActivity
import io.zerotermux.next.R
import io.zerotermux.next.common.plainText
import io.zerotermux.next.environment.data.EnvironmentSnapshot
import io.zerotermux.next.environment.ui.label
import io.zerotermux.next.ssh.data.SshHost

/** What a launcher shortcut (long press on the app icon) asks the app to do. */
internal enum class ShortcutAction(val action: String) {
    Continue("io.zerotermux.next.action.CONTINUE"),
    NewSession("io.zerotermux.next.action.NEW_SESSION"),
    Ssh("io.zerotermux.next.action.SSH"),
    Plugins("io.zerotermux.next.action.PLUGINS"),
    Repair("io.zerotermux.next.action.REPAIR");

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
