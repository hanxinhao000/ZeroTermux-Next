package dev.zerotermux.plugins

import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.PluginRuntimeRef
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeProfile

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
    /**
     * The installed plugin.json declares manifest schema 1: protocol v2 cannot run it, so it
     * stays disabled until a schema-2 package replaces it — the detail page's "needs update".
     */
    val outdatedSchema: Boolean = false,
) {
    val id: String get() = manifest.id
    val install: PluginInstall get() = PluginInstall(manifest.version, enabled, environments)

    /**
     * Whether the plugin may touch [environment]: its declared os-release words and the
     * user's per-environment choice. Enabled state and `requires` are checked separately —
     * requires narrows script contributions per environment, it never gates the install.
     */
    fun appliesTo(environment: LinuxEnvironment): Boolean =
        (manifest.environments == null || environmentsMatch(manifest.environments, environment)) &&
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
 * Runtimes whose engines can host plugin scripts; AVF and chroot have no script launch path.
 * Plugin runtimes host scripts through the same PRoot launch their sessions use.
 */
internal val SCRIPT_HOST_RUNTIMES =
    setOf(RuntimeKind.Termux, RuntimeKind.PRoot, RuntimeKind.ChrootNg, RuntimeKind.Plugin)

/**
 * The enabled plugins' terminal actions whose script contributions apply to [environment]:
 * enabled, the user's environment choice, a script-hosting runtime with files on disk, and
 * the manifest's `environments`/`requires` rules ([PluginManifest.scriptsApplyTo]).
 */
internal fun List<InstalledPlugin>.terminalActionsFor(
    environment: LinuxEnvironment,
    profile: RuntimeProfile?,
): List<TerminalPluginAction> =
    filter {
        it.enabled && it.appliesTo(environment) &&
            it.manifest.scriptsApplyTo(environment, profile) &&
            environment.runtime in SCRIPT_HOST_RUNTIMES
    }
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

/** The enabled plugins' info rows whose script contributions apply to [environment]. */
internal fun List<InstalledPlugin>.infoRowsFor(
    environment: LinuxEnvironment,
    profile: RuntimeProfile?,
): List<InfoRowSpec> =
    filter {
        it.enabled && it.appliesTo(environment) &&
            it.manifest.scriptsApplyTo(environment, profile) &&
            environment.runtime in SCRIPT_HOST_RUNTIMES
    }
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
