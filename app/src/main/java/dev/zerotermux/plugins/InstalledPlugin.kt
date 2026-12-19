package dev.zerotermux.plugins

import androidx.compose.ui.graphics.vector.ImageVector
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.PluginRuntimeRef
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.plugins.deps.PluginDependencyIssue

/**
 * A plugin installed from a `.ztplugin` file: the manifest of its current version plus the
 * per-plugin state the user chose (enabled, which environments it applies to).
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
    /** Unmet runtime dependencies blocking this plugin; non-empty keeps [enabled] false. */
    val dependencyIssues: List<PluginDependencyIssue> = emptyList(),
    /** Parsed monochrome icon from the installed package; null shows the fallback initial. */
    val icon: ImageVector? = null,
) {
    val id: String get() = manifest.id
    val dependencyBlocked: Boolean get() = dependencyIssues.isNotEmpty()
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

/** [environments] null means the plugin applies to every environment it supports. */
internal data class PluginInstall(val version: String, val enabled: Boolean, val environments: Set<Long>? = null)

/** A terminal "More" menu entry backed by a plugin script, panel or page. */
internal data class TerminalPluginAction(
    val plugin: InstalledPlugin,
    val action: TerminalActionContribution,
    /** The page or panel this action opens, resolved from the same plugin's contributions; null for script-only actions. */
    val target: PluginUiTarget?,
)

/** An environment-details plugin row backed by a plugin script, panel or page. */
internal data class EnvironmentPluginAction(
    val plugin: InstalledPlugin,
    val action: EnvironmentActionContribution,
    /** The page or panel this action opens, resolved from the same plugin's contributions; null for script-only actions. */
    val target: PluginUiTarget?,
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
    /** The contributing plugin's name, for the source line the app adds under every plugin row. */
    val pluginName: LocalizedText,
    val rowId: String,
    val label: LocalizedText,
    val result: PluginCallResult?,
)

/**
 * Runtimes whose engines can host plugin scripts; AVF has no script launch path.
 * Plugin runtimes host scripts through the same PRoot launch their sessions use.
 */
internal val SCRIPT_HOST_RUNTIMES =
    setOf(RuntimeKind.Termux, RuntimeKind.PRoot, RuntimeKind.ChrootNg, RuntimeKind.Chroot, RuntimeKind.Plugin)

/**
 * Whether this plugin's script contributions may appear in [environment]: enabled, the user's
 * environment choice, a script-hosting runtime with files on disk, and the manifest's
 * `environments`/`requires` rules ([PluginManifest.scriptsApplyTo]).
 */
private fun InstalledPlugin.scriptsApplyTo(
    environment: LinuxEnvironment,
    profile: RuntimeProfile?,
): Boolean =
    enabled && appliesTo(environment) &&
        manifest.scriptsApplyTo(environment, profile) &&
        environment.runtime in SCRIPT_HOST_RUNTIMES

/** The page or panel contribution [id] names; page and panel ids are unique across both lists. */
/** The page or panel [id] names among this manifest's contributions. */
internal fun PluginManifest.uiTarget(id: String): PluginUiTarget? =
    contributions.panels.find { it.id == id }?.let(PluginUiTarget::Panel)
        ?: contributions.pages.find { it.id == id }?.let(PluginUiTarget::Page)

/** The enabled plugins' terminal actions whose script contributions apply to [environment]. */
internal fun List<InstalledPlugin>.terminalActionsFor(
    environment: LinuxEnvironment,
    profile: RuntimeProfile?,
): List<TerminalPluginAction> =
    filter { it.scriptsApplyTo(environment, profile) }
        .flatMap { plugin ->
            plugin.manifest.contributions.terminalActions.mapNotNull { action ->
                if (action.script == null && action.panel == null) {
                    null
                } else {
                    TerminalPluginAction(
                        plugin = plugin,
                        action = action,
                        target = action.panel?.let(plugin.manifest::uiTarget),
                    )
                }
            }
        }

/** One key a plugin appends to the extra-keys layout (`extraKeyAdditions`), in manifest order. */
internal data class PluginExtraKey(
    val plugin: InstalledPlugin,
    val additionId: String,
    val index: Int,
    val spec: ExtraKeySpec,
    /** The page or panel a [ExtraKeySpec.Page] key opens; null for the other kinds. */
    val target: PluginUiTarget?,
)

/**
 * The enabled plugins' appended keys for [environment]. Text keys run nothing, so they need
 * only the plugin to apply; script and page keys also need an environment that hosts scripts
 * ([scripts]) and the manifest's script rules.
 */
internal fun List<InstalledPlugin>.extraKeysFor(
    environment: LinuxEnvironment,
    profile: RuntimeProfile?,
    scripts: Boolean,
): List<PluginExtraKey> =
    filter { it.enabled && it.appliesTo(environment) }
        .flatMap { plugin ->
            val scriptsOk = scripts && plugin.scriptsApplyTo(environment, profile)
            plugin.manifest.contributions.extraKeyAdditions.flatMap { addition ->
                addition.keys.mapIndexedNotNull { index, spec ->
                    when (spec) {
                        is ExtraKeySpec.Text -> PluginExtraKey(plugin, addition.id, index, spec, null)
                        is ExtraKeySpec.Script ->
                            if (scriptsOk) PluginExtraKey(plugin, addition.id, index, spec, null) else null
                        is ExtraKeySpec.Page -> {
                            val target = plugin.manifest.uiTarget(spec.page)
                            if (scriptsOk && target != null) PluginExtraKey(plugin, addition.id, index, spec, target) else null
                        }
                    }
                }
            }
        }

/** The enabled plugins' environment actions whose script contributions apply to [environment]. */
internal fun List<InstalledPlugin>.environmentActionsFor(
    environment: LinuxEnvironment,
    profile: RuntimeProfile?,
): List<EnvironmentPluginAction> =
    filter { it.scriptsApplyTo(environment, profile) }
        .flatMap { plugin ->
            plugin.manifest.contributions.environmentActions.mapNotNull { action ->
                if (action.script == null && action.panel == null) {
                    null
                } else {
                    EnvironmentPluginAction(
                        plugin = plugin,
                        action = action,
                        target = action.panel?.let(plugin.manifest::uiTarget),
                    )
                }
            }
        }

/** The enabled plugins' info rows whose script contributions apply to [environment]. */
internal fun List<InstalledPlugin>.infoRowsFor(
    environment: LinuxEnvironment,
    profile: RuntimeProfile?,
): List<InfoRowSpec> =
    filter { it.scriptsApplyTo(environment, profile) }
        .flatMap { plugin ->
            plugin.manifest.contributions.infoRows.map { InfoRowSpec(plugin, it) }
        }

/** What a plugin detail page's settings entry opens: the declared page or panel and the environment it runs in. */
internal data class PluginSettings(
    val target: PluginUiTarget,
    val environment: LinuxEnvironment,
)

/** The page or panel [PluginManifest.settings] names; null when the manifest declares none. */
private val PluginManifest.settingsTarget: PluginUiTarget?
    get() = settings?.let(::uiTarget)

/**
 * The plugin's settings target: its declared page or panel plus the environment its script
 * runs in — the applicable environments that can host scripts, most recently used first.
 * Null when the plugin has no settings target, is disabled, or no environment qualifies;
 * the entry stays hidden.
 */
internal fun InstalledPlugin.settings(
    environments: List<LinuxEnvironment>,
    profileFor: (LinuxEnvironment) -> RuntimeProfile?,
    supportsScripts: (LinuxEnvironment) -> Boolean,
): PluginSettings? {
    val target = manifest.settingsTarget ?: return null
    val environment = environments
        .filter {
            scriptsApplyTo(it, profileFor(it)) && it.lastUsedAt != null && supportsScripts(it)
        }
        .maxByOrNull { it.lastUsedAt ?: 0L }
        ?: return null
    return PluginSettings(target, environment)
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
