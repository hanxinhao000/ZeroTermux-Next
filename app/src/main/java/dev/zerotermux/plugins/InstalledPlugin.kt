package dev.zerotermux.plugins

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.PluginRuntimeRef
import dev.zerotermux.environment.RuntimeKind

/**
 * A plugin installed from a `.ztplugin` file: the manifest of its current version plus the
 * per-plugin state the user chose (enabled, which environments it applies to). This is the real
 * counterpart of the catalog's example [Plugin]s; the two never share an id.
 */
internal data class InstalledPlugin(
    val manifest: PluginManifest,
    /** The version `previous` names on disk, when a rollback target exists. */
    val previousVersion: String?,
    val enabled: Boolean,
    /** null means the plugin applies to every environment it supports. */
    val environments: Set<Long>?,
    /** The version directory's content changed after install; the plugin stays disabled. */
    val tampered: Boolean = false,
) {
    val id: String get() = manifest.id
    val install: PluginInstall get() = PluginInstall(manifest.version, enabled, environments)

    /**
     * Whether the plugin may touch [environment]: its declared distributions and the user's
     * per-environment choice. Enabled state is checked separately. Runtime support is part of
     * [appliesTo] on [PluginEntry] instead, because script hosting also needs real files.
     */
    fun appliesTo(environment: LinuxEnvironment): Boolean =
        (manifest.environments == null || environment.distribution.pluginEnvironment in manifest.environments) &&
            (environments == null || environment.id in environments)
}

/** A terminal "More" menu entry backed by a plugin script or panel. */
internal data class TerminalPluginAction(
    val plugin: InstalledPlugin,
    val action: TerminalActionContribution,
    /** The panel this action opens, resolved from the same plugin's contributions; null for script-only actions. */
    val panel: PanelContribution?,
)

/** An environment-details plugin row backed by a plugin script or panel. */
internal data class EnvironmentPluginAction(
    val plugin: InstalledPlugin,
    val action: EnvironmentActionContribution,
    /** The panel this action opens, resolved from the same plugin's contributions; null for script-only actions. */
    val panel: PanelContribution?,
)

/** One info row on the environment details page, backed by a plugin script. */
internal data class InfoRowSpec(
    val plugin: InstalledPlugin,
    val row: InfoRowContribution,
)

/**
 * An info row as the details page draws it: the resolved label plus the script's latest answer.
 * [result] is null while the first call is still running.
 */
internal data class PluginInfoRow(
    val pluginId: String,
    val rowId: String,
    val label: LocalizedText,
    val result: PluginCallResult?,
)

/**
 * The manifest's distribution names map onto the app's buckets one to one; both enums share
 * the names, and [PluginEnvironment.Other] covers every distribution without its own bucket.
 */
internal val PluginEnvironment.distribution: Distribution
    get() = when (this) {
        PluginEnvironment.Termux -> Distribution.Termux
        PluginEnvironment.Debian -> Distribution.Debian
        PluginEnvironment.Ubuntu -> Distribution.Ubuntu
        PluginEnvironment.Alpine -> Distribution.Alpine
        PluginEnvironment.Other -> Distribution.Other
    }

internal val Distribution.pluginEnvironment: PluginEnvironment
    get() = when (this) {
        Distribution.Termux -> PluginEnvironment.Termux
        Distribution.Debian -> PluginEnvironment.Debian
        Distribution.Ubuntu -> PluginEnvironment.Ubuntu
        Distribution.Alpine -> PluginEnvironment.Alpine
        Distribution.Other, Distribution.Kali, Distribution.Arch, Distribution.Fedora, Distribution.Rocky, Distribution.OpenSuse, Distribution.OpenEuler, Distribution.Void -> PluginEnvironment.Other
    }

/**
 * Runtimes whose engines can host plugin scripts; AVF and chroot have no script launch path.
 * Plugin runtimes host scripts through the same PRoot launch their sessions use.
 */
internal val SCRIPT_HOST_RUNTIMES =
    setOf(RuntimeKind.Termux, RuntimeKind.PRoot, RuntimeKind.ChrootNg, RuntimeKind.Plugin)

/**
 * Whether this plugin's script contributions may appear in [environment]: enabled, declared
 * for it, and hosted by a runtime that can run scripts. TEMP(plugin-v2-manifest): the
 * manifest ticket's os-release `environments` match and `requires` check land inside
 * [InstalledPlugin.appliesTo] and their own function at merge — this is the one call site.
 */
private fun InstalledPlugin.scriptsApplyTo(environment: LinuxEnvironment): Boolean =
    enabled && appliesTo(environment) && environment.runtime in SCRIPT_HOST_RUNTIMES

/** The enabled plugins' terminal actions that apply to [environment]. */
internal fun List<InstalledPlugin>.terminalActionsFor(environment: LinuxEnvironment): List<TerminalPluginAction> =
    filter { it.scriptsApplyTo(environment) }
        .flatMap { plugin ->
            plugin.manifest.contributions.terminalActions.mapNotNull { action ->
                if (action.script == null && action.panel == null) {
                    null
                } else {
                    TerminalPluginAction(
                        plugin = plugin,
                        action = action,
                        panel = action.panel?.let { panelId ->
                            plugin.manifest.contributions.panels.find { it.id == panelId }
                        },
                    )
                }
            }
        }

/** The enabled plugins' environment actions that apply to [environment]. */
internal fun List<InstalledPlugin>.environmentActionsFor(environment: LinuxEnvironment): List<EnvironmentPluginAction> =
    filter { it.scriptsApplyTo(environment) }
        .flatMap { plugin ->
            plugin.manifest.contributions.environmentActions.mapNotNull { action ->
                if (action.script == null && action.panel == null) {
                    null
                } else {
                    EnvironmentPluginAction(
                        plugin = plugin,
                        action = action,
                        panel = action.panel?.let { panelId ->
                            plugin.manifest.contributions.panels.find { it.id == panelId }
                        },
                    )
                }
            }
        }

/** The enabled plugins' info rows that apply to [environment]. */
internal fun List<InstalledPlugin>.infoRowsFor(environment: LinuxEnvironment): List<InfoRowSpec> =
    filter { it.scriptsApplyTo(environment) }
        .flatMap { plugin ->
            plugin.manifest.contributions.infoRows.map { InfoRowSpec(plugin, it) }
        }

/** What a plugin detail page's settings entry opens: the declared panel and the environment it runs in. */
internal data class PluginSettings(
    val panel: PanelContribution,
    val environment: LinuxEnvironment,
)

/** The panel [PluginManifest.settings] names; null when the manifest declares none. */
private val PluginManifest.settingsPanel: PanelContribution?
    get() = settings?.let { id -> contributions.panels.find { it.id == id } }

/**
 * The plugin's settings target: its declared panel plus the environment its script runs in —
 * the applicable environments that can host scripts, most recently used first. Null when the
 * plugin has no settings panel, is disabled, or no environment qualifies; the entry stays hidden.
 */
internal fun InstalledPlugin.settings(
    environments: List<LinuxEnvironment>,
    supportsScripts: (LinuxEnvironment) -> Boolean,
): PluginSettings? {
    val panel = manifest.settingsPanel ?: return null
    val environment = environments
        .filter { scriptsApplyTo(it) && it.lastUsedAt != null && supportsScripts(it) }
        .maxByOrNull { it.lastUsedAt ?: 0L }
        ?: return null
    return PluginSettings(panel, environment)
}

/** A runtime a plugin provides, before its names are resolved for the current language. */
internal data class PluginRuntimeContribution(
    val ref: PluginRuntimeRef,
    val name: LocalizedText,
    val pluginName: LocalizedText,
)

/**
 * The runtimes [plugins] provide to the creation flow and environment labels;
 * [enabledOnly] limits the picker to enabled plugins while names resolve for all.
 */
internal fun List<InstalledPlugin>.runtimeContributions(enabledOnly: Boolean): List<PluginRuntimeContribution> =
    filter { !enabledOnly || it.enabled }.flatMap { plugin ->
        plugin.manifest.contributions.runtimes.map { runtime ->
            PluginRuntimeContribution(
                ref = PluginRuntimeRef(plugin.id, runtime.id),
                name = runtime.name,
                pluginName = plugin.manifest.name,
            )
        }
    }
