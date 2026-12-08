package dev.zerotermux.app

import android.content.Context
import android.content.Intent
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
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
 * A shortcut request as delivered to the app: the action plus what its label promised. The
 * environment or host id keeps a cold start honest — there is no in-memory session to resume yet,
 * so the request opens a new session in the named environment or connects the named host.
 */
internal data class ShortcutRequest(
    val action: ShortcutAction,
    val environmentId: Long? = null,
    val hostId: String? = null,
) {
    companion object {
        const val EXTRA_ENVIRONMENT_ID = "dev.zerotermux.extra.ENVIRONMENT_ID"
        const val EXTRA_HOST_ID = "dev.zerotermux.extra.HOST_ID"
        /** Marks an intent that came through [ShortcutActivity]; anything else is ignored. */
        const val EXTRA_FROM_SHORTCUT = "dev.zerotermux.extra.FROM_SHORTCUT"

        fun from(intent: Intent?): ShortcutRequest? {
            if (intent?.getBooleanExtra(EXTRA_FROM_SHORTCUT, false) != true) return null
            val action = ShortcutAction.from(intent) ?: return null
            return ShortcutRequest(
                action = action,
                environmentId = if (intent.hasExtra(EXTRA_ENVIRONMENT_ID)) {
                    intent.getLongExtra(EXTRA_ENVIRONMENT_ID, -1L)
                } else {
                    null
                },
                hostId = intent.getStringExtra(EXTRA_HOST_ID),
            )
        }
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

    fun shortcut(
        action: ShortcutAction,
        short: String,
        long: String,
        icon: Int,
        configure: Intent.() -> Unit = {},
    ) =
        ShortcutInfoCompat.Builder(context, action.name)
            .setShortLabel(short)
            .setLongLabel(long)
            .setIcon(IconCompat.createWithResource(context, icon))
            .setIntent(
                Intent().setClass(context, ShortcutActivity::class.java)
                    .setAction(action.action)
                    .apply(configure),
            )
            .build()

    val shortcuts = buildList {
        if (environmentName != null && latestEnvironment != null) {
            val bindEnvironment: Intent.() -> Unit = {
                putExtra(ShortcutRequest.EXTRA_ENVIRONMENT_ID, latestEnvironment.id)
            }
            add(shortcut(
                ShortcutAction.Continue,
                context.getString(R.string.shortcut_continue),
                context.getString(R.string.continue_using, environmentName).plainText(),
                R.drawable.shortcut_history,
                bindEnvironment,
            ))
            add(shortcut(
                ShortcutAction.NewSession,
                context.getString(R.string.new_session),
                context.getString(R.string.shortcut_new_session_in, environmentName),
                R.drawable.shortcut_terminal,
                bindEnvironment,
            ))
        }
        if (lastHost != null) {
            add(shortcut(
                ShortcutAction.Ssh,
                context.getString(R.string.shortcut_ssh),
                context.getString(R.string.shortcut_connect_to, lastHost.name),
                R.drawable.shortcut_server,
            ) { putExtra(ShortcutRequest.EXTRA_HOST_ID, lastHost.id) })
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
