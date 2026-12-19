package dev.zerotermux.app

import android.content.Context
import android.content.Intent
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import dev.zerotermux.R
import dev.zerotermux.common.plainText
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentSnapshot
import dev.zerotermux.environment.label
import dev.zerotermux.ssh.SshHost
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** What a launcher shortcut (long press on the app icon) asks the app to do. */
internal enum class ShortcutAction(val action: String) {
    Continue("dev.zerotermux.action.CONTINUE"),
    NewSession("dev.zerotermux.action.NEW_SESSION"),
    Ssh("dev.zerotermux.action.SSH"),
    Plugins("dev.zerotermux.action.PLUGINS"),
    Repair("dev.zerotermux.action.REPAIR"),
}

/**
 * A shortcut request as delivered to the app: the action plus what its label promised. The
 * environment or host id keeps a cold start honest — there is no in-memory session to resume yet,
 * so the request opens a new session in the named environment or connects the named host.
 * Only [ShortcutActivity] parses shortcut intents; [ShortcutHandoff] carries the result to
 * MainActivity inside the process.
 */
internal data class ShortcutRequest(
    val action: ShortcutAction,
    val environmentId: Long? = null,
    val hostId: String? = null,
) {
    companion object {
        const val EXTRA_ENVIRONMENT_ID = "dev.zerotermux.extra.ENVIRONMENT_ID"
        const val EXTRA_HOST_ID = "dev.zerotermux.extra.HOST_ID"
    }
}

/**
 * Keeps shortcut payloads in-process because the launcher activity is exported. A random token
 * sent only to that activity binds each launch to its request, and consuming it prevents replay.
 */
internal object ShortcutHandoff {
    /** Extra on the MainActivity intent naming the issued request. */
    const val EXTRA_TOKEN = "dev.zerotermux.extra.SHORTCUT_HANDOFF"

    private val pending = ConcurrentHashMap<String, ShortcutRequest>()

    /** Registers [request] for one MainActivity launch and returns the token naming it. */
    fun issue(request: ShortcutRequest): String {
        val token = UUID.randomUUID().toString()
        pending[token] = request
        return token
    }

    /** Returns and forgets the request [token] names; anything else yields null. */
    fun consume(token: String?): ShortcutRequest? = token?.let { pending.remove(it) }
}

/**
 * What the dynamic shortcuts would show, reduced to the fields that decide it: the environment
 * the most recent session lives in (its id plus the two sources its label resolves from) and
 * the SSH host a shortcut connects. Everything else in the snapshot — live activity readings,
 * storage, session timestamps — cannot change a label, so it must not retrigger publishing:
 * [ShortcutManagerCompat.setDynamicShortcuts] writes to disk every time it runs.
 */
internal data class AppShortcutContent(
    val environmentId: Long?,
    val environmentCustomName: String?,
    val environmentDistribution: Distribution?,
    val hostId: String?,
    val hostName: String?,
)

/** The [AppShortcutContent] of the current state; equal content means equal shortcuts. */
internal fun appShortcutContent(
    snapshot: EnvironmentSnapshot,
    sshHosts: List<SshHost>,
): AppShortcutContent {
    val latestEnvironment = snapshot.latest
        ?.let { latest -> snapshot.environments.find { it.id == latest.environmentId } }
    val lastHost = sshHosts.filter { it.lastConnectedAt != null }.maxByOrNull { it.lastConnectedAt!! }
        ?: sshHosts.firstOrNull()
    return AppShortcutContent(
        environmentId = latestEnvironment?.id,
        environmentCustomName = latestEnvironment?.customName,
        environmentDistribution = latestEnvironment?.distribution,
        hostId = lastHost?.id,
        hostName = lastHost?.name,
    )
}

/**
 * Publishes the dynamic shortcuts from [content], so each one names what it opens:
 * the last session, a new session in that environment, the last SSH host and the plugin market.
 * Repair is a static shortcut in res/xml/shortcuts.xml.
 *
 * Runs on the IO dispatcher: setting the shortcuts is a blocking call into the system, which
 * stores them on disk, and the composition that starts it is on the main thread during the
 * first frames of a cold start.
 */
internal suspend fun publishAppShortcuts(context: Context, content: AppShortcutContent) {
    withContext(Dispatchers.IO) {
        val environmentName = content.environmentDistribution?.let { distribution ->
            content.environmentCustomName ?: context.getString(distribution.label)
        }
        val hostName = content.hostName
        val hostId = content.hostId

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
            if (environmentName != null && content.environmentId != null) {
                val bindEnvironment: Intent.() -> Unit = {
                    putExtra(ShortcutRequest.EXTRA_ENVIRONMENT_ID, content.environmentId)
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
            if (hostId != null && hostName != null) {
                add(shortcut(
                    ShortcutAction.Ssh,
                    context.getString(R.string.shortcut_ssh),
                    context.getString(R.string.shortcut_connect_to, hostName),
                    R.drawable.shortcut_server,
                ) { putExtra(ShortcutRequest.EXTRA_HOST_ID, hostId) })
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
                context.getString(R.string.plugins),
                context.getString(R.string.plugins),
                R.drawable.shortcut_plugins,
            ))
        }
        ShortcutManagerCompat.setDynamicShortcuts(context, shortcuts)
    }
}
