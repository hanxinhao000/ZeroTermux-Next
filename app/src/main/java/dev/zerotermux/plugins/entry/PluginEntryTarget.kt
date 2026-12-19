package dev.zerotermux.plugins.entry

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONException
import org.json.JSONObject

/**
 * What a plugin entry point refers to (doc/runtime.md, Plugins; the `shortcuts` and
 * `onBoot` manifest fields resolve to these): a terminal or environment action, a
 * panel, a page, or — for boot targets only — an `onBoot` contribution, all bound to one
 * environment. Every stored form (pinned shortcut, boot toggle, home entry) and
 * every intent extra carries the same canonical [key] string, so one codec covers
 * storage, intents and shortcut ids.
 */
internal sealed interface PluginEntryTarget {
    val pluginId: String
    val environmentId: Long

    /** An item of a plugin's `terminalActions`, run inside [environmentId]. */
    data class TerminalAction(
        override val pluginId: String,
        override val environmentId: Long,
        val actionId: String,
    ) : PluginEntryTarget

    /** An item of a plugin's `environmentActions`, run inside [environmentId]. */
    data class EnvironmentAction(
        override val pluginId: String,
        override val environmentId: Long,
        val actionId: String,
    ) : PluginEntryTarget

    /** A `panels` contribution opened inside [environmentId]. */
    data class Panel(
        override val pluginId: String,
        override val environmentId: Long,
        val panelId: String,
    ) : PluginEntryTarget

    /** A `pages` contribution opened inside [environmentId]. */
    data class Page(
        override val pluginId: String,
        override val environmentId: Long,
        val pageId: String,
    ) : PluginEntryTarget

    /**
     * An `onBoot` contribution run inside [environmentId] when the device boots;
     * [contributionId] is the manifest entry's `id`, which resolves to its script.
     */
    data class Boot(
        override val pluginId: String,
        override val environmentId: Long,
        val contributionId: String,
    ) : PluginEntryTarget

    /**
     * The canonical string form: a small JSON object built in a fixed field order so
     * equal targets always produce equal keys (dedup and lookup depend on it).
     */
    val key: String get() = PluginEntryCodec.encode(this)

    companion object {
        /** The target [key] names, or null when [key] is absent or malformed. */
        fun parse(key: String?): PluginEntryTarget? = PluginEntryCodec.decode(key)
    }
}

/** The intent action and extras the pin trampoline shares with the store and receivers. */
internal object PluginEntryContract {
    const val ACTION = "dev.zerotermux.action.PLUGIN_ENTRY"
    const val EXTRA_TARGET = "dev.zerotermux.extra.PLUGIN_ENTRY_TARGET"

    /**
     * Fully-qualified name of the non-exported trampoline activity
     * (`dev.zerotermux.app.PluginEntryActivity`). Referenced by name rather than class
     * because the architecture rules keep `plugins` from importing `app`; a source-scan
     * test keeps the two in sync.
     */
    const val TRAMPOLINE_CLASS = "dev.zerotermux.app.PluginEntryActivity"

    /** Extras on the pin-confirmation broadcast [PluginEntryPinReceiver] receives. */
    const val EXTRA_PIN_SHORTCUT_ID = "dev.zerotermux.extra.PLUGIN_ENTRY_PIN_ID"
    const val EXTRA_PIN_TARGET = "dev.zerotermux.extra.PLUGIN_ENTRY_PIN_TARGET"
}

/**
 * Carries a [PluginEntryTarget] from the non-exported trampoline activity to
 * MainActivity inside the process, the same single-use-token pattern
 * `ShortcutHandoff` uses for launcher shortcuts: MainActivity is exported, so it must
 * never parse entry payloads straight from an incoming intent.
 */
internal object PluginEntryHandoff {
    /** Extra on the MainActivity intent naming the issued target. */
    const val EXTRA_TOKEN = "dev.zerotermux.extra.PLUGIN_ENTRY_HANDOFF"

    private val pending = ConcurrentHashMap<String, PluginEntryTarget>()

    /** Registers [target] for one MainActivity launch and returns the token naming it. */
    fun issue(target: PluginEntryTarget): String {
        val token = UUID.randomUUID().toString()
        pending[token] = target
        return token
    }

    /** Returns and forgets the target [token] names; anything else yields null. */
    fun consume(token: String?): PluginEntryTarget? = token?.let { pending.remove(it) }
}

/**
 * The one codec between [PluginEntryTarget] and its string form. The JSON is assembled
 * by hand in a fixed order — org.json's JSONObject does not keep key order, and the
 * key doubles as a dedup identity — while parsing goes through JSONObject, which is
 * order-insensitive anyway.
 */
internal object PluginEntryCodec {

    private const val KIND_TERMINAL_ACTION = "ta"
    private const val KIND_ENVIRONMENT_ACTION = "ea"
    private const val KIND_PANEL = "pa"
    private const val KIND_PAGE = "pg"
    private const val KIND_BOOT = "bt"

    fun encode(target: PluginEntryTarget): String {
        val kind = when (target) {
            is PluginEntryTarget.TerminalAction -> KIND_TERMINAL_ACTION
            is PluginEntryTarget.EnvironmentAction -> KIND_ENVIRONMENT_ACTION
            is PluginEntryTarget.Panel -> KIND_PANEL
            is PluginEntryTarget.Page -> KIND_PAGE
            is PluginEntryTarget.Boot -> KIND_BOOT
        }
        val ref = when (target) {
            is PluginEntryTarget.TerminalAction -> target.actionId
            is PluginEntryTarget.EnvironmentAction -> target.actionId
            is PluginEntryTarget.Panel -> target.panelId
            is PluginEntryTarget.Page -> target.pageId
            is PluginEntryTarget.Boot -> target.contributionId
        }
        return """{"k":"$kind","p":"${escape(target.pluginId)}","e":${target.environmentId},"r":"${escape(ref)}"}"""
    }

    /** The target [raw] names; null for anything that is not a complete, known encoding. */
    fun decode(raw: String?): PluginEntryTarget? {
        val text = raw?.takeIf { it.isNotBlank() } ?: return null
        val json = try {
            JSONObject(text)
        } catch (e: JSONException) {
            return null
        }
        val pluginId = json.optString("p").takeIf { it.isNotEmpty() } ?: return null
        val environmentId = if (json.has("e")) json.optLong("e", -1L) else -1L
        if (environmentId < 0) return null
        val ref = json.optString("r").takeIf { it.isNotEmpty() } ?: return null
        return when (json.optString("k")) {
            KIND_TERMINAL_ACTION -> PluginEntryTarget.TerminalAction(pluginId, environmentId, ref)
            KIND_ENVIRONMENT_ACTION -> PluginEntryTarget.EnvironmentAction(pluginId, environmentId, ref)
            KIND_PANEL -> PluginEntryTarget.Panel(pluginId, environmentId, ref)
            KIND_PAGE -> PluginEntryTarget.Page(pluginId, environmentId, ref)
            KIND_BOOT -> PluginEntryTarget.Boot(pluginId, environmentId, ref)
            else -> null
        }
    }

    /** The escapes a JSON string literal needs; plugin ids and refs are usually plain already. */
    private fun escape(value: String): String = buildString(value.length) {
        for (c in value) {
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
            }
        }
    }
}
