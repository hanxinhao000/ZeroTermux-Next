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
 * Runtimes whose engines can host plugin scripts; AVF has no script launch path.
 * Plugin runtimes host scripts through the same PRoot launch their sessions use.
 */
internal val SCRIPT_HOST_RUNTIMES =
    setOf(RuntimeKind.Termux, RuntimeKind.PRoot, RuntimeKind.ChrootNg, RuntimeKind.Chroot, RuntimeKind.Plugin)

/** The enabled plugins' terminal actions that apply to [environment]. */
internal fun List<InstalledPlugin>.terminalActionsFor(environment: LinuxEnvironment): List<TerminalPluginAction> =
    filter { it.enabled && it.appliesTo(environment) && environment.runtime in SCRIPT_HOST_RUNTIMES }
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

/** The enabled plugins' info rows that apply to [environment]. */
internal fun List<InstalledPlugin>.infoRowsFor(environment: LinuxEnvironment): List<InfoRowSpec> =
    filter { it.enabled && it.appliesTo(environment) && environment.runtime in SCRIPT_HOST_RUNTIMES }
        .flatMap { plugin ->
            plugin.manifest.contributions.infoRows.map { InfoRowSpec(plugin, it) }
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
