package dev.zerotermux.plugins

import dev.zerotermux.plugins.region.RegionId

/**
 * Where a pushed interface item came from, so a tap can be handed back to the program that
 * pushed it (`surface/activate`, protocol 3 spec 4.3). [session] is null for a value pushed
 * for the whole environment.
 */
internal data class PushedItem(val region: RegionId, val session: Long?)

/** What a settings row does when tapped: runs one of its plugin's scripts or asks its program. */
internal sealed interface SettingsRowAction {
    data class Script(val script: String, val run: PluginRunMode?, val environmentId: Long) : SettingsRowAction

    /** The program handles it; [environmentId] names the instance, null when the app picks one. */
    data class Program(val pushed: PushedItem?, val environmentId: Long?) : SettingsRowAction
}

/**
 * One row of the plugin group at the end of the settings page (plan E1, `settings.entries@1`).
 * [key] is unique across plugins and sources, for lists and for remembering state.
 */
internal sealed interface PluginSettingsRow {
    val plugin: InstalledPlugin
    val title: LocalizedText
    val key: String

    /** A schema 2 plugin's `settings` entry: opens the plugin's own page, where that interface lives. */
    data class OwnPage(override val plugin: InstalledPlugin) : PluginSettingsRow {
        override val title: LocalizedText get() = plugin.manifest.name
        override val key: String get() = "${plugin.id}/settings"
    }

    /** Opens [page], one of the plugin's pages or panels, in [environmentId] (null: the app picks one). */
    data class Page(
        override val plugin: InstalledPlugin,
        val id: String,
        override val title: LocalizedText,
        val page: String,
        val environmentId: Long?,
    ) : PluginSettingsRow {
        override val key: String get() = "${plugin.id}/$id"
    }

    /** A switch; [checked] is null while a script-backed row's state is still being read. */
    data class Toggle(
        override val plugin: InstalledPlugin,
        val id: String,
        override val title: LocalizedText,
        val checked: Boolean?,
        val action: SettingsRowAction,
    ) : PluginSettingsRow {
        override val key: String get() = "${plugin.id}/$id"
    }

    data class Action(
        override val plugin: InstalledPlugin,
        val id: String,
        override val title: LocalizedText,
        val action: SettingsRowAction,
    ) : PluginSettingsRow {
        override val key: String get() = "${plugin.id}/$id"
    }
}
