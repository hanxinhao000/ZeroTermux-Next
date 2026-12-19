package dev.zerotermux.app

import androidx.compose.runtime.Composable
import dev.zerotermux.R
import dev.zerotermux.common.stringResource
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.ui.HomeEntryRow
import dev.zerotermux.environment.ui.displayName
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.entry.PluginBootOffer
import dev.zerotermux.plugins.entry.PluginEntryInvalidReason
import dev.zerotermux.plugins.entry.PluginEntryOffer
import dev.zerotermux.plugins.entry.PluginEntryResolution
import dev.zerotermux.plugins.entry.PluginEntryTarget
import dev.zerotermux.plugins.entry.PluginHomeEntry
import dev.zerotermux.plugins.ui.PluginBootRow
import dev.zerotermux.plugins.ui.PluginEntryRow
import dev.zerotermux.plugins.ui.pluginSourceText
import dev.zerotermux.plugins.ui.resolve

/** The text that says why a stored plugin entry cannot run any more. */
internal fun entryInvalidReasonRes(reason: PluginEntryInvalidReason): Int = when (reason) {
    PluginEntryInvalidReason.PluginMissing -> R.string.plugin_entry_plugin_missing
    PluginEntryInvalidReason.PluginDisabled -> R.string.plugin_entry_plugin_disabled
    PluginEntryInvalidReason.EnvironmentMissing -> R.string.plugin_entry_environment_missing
    PluginEntryInvalidReason.TargetMissing -> R.string.plugin_entry_target_missing
    PluginEntryInvalidReason.EnvironmentUnsupported -> R.string.plugin_entry_environment_unsupported
    PluginEntryInvalidReason.RepairMode -> R.string.plugin_entry_repair_mode
}

/**
 * The detail page's entry rows for [pluginId]: every entry it offers now, then any entry
 * still on the home page that no longer resolves (the plugin was turned off, say), so the
 * person can take it off the home page from here as the home row tells them to.
 */
@Composable
internal fun pluginEntryRows(
    pluginId: String,
    offers: List<PluginEntryOffer>,
    homeEntries: List<PluginHomeEntry>,
    pinnedKeys: Set<String>,
    plugins: List<InstalledPlugin>,
    environments: List<LinuxEnvironment>,
): List<PluginEntryRow> {
    val homeKeys = homeEntries.mapTo(HashSet()) { it.target.key }
    val offered = offers.filter { it.target.pluginId == pluginId }
    val offeredKeys = offered.mapTo(HashSet()) { it.target.key }
    val live = offered.map { offer ->
        PluginEntryRow(
            key = offer.target.key,
            title = (offer.shortcut?.title ?: offer.launch.title).resolve(),
            environment = offer.launch.environment.displayName(),
            pinned = offer.target.key in pinnedKeys,
            onHome = offer.target.key in homeKeys,
        )
    }
    val stale = homeEntries
        .filter { it.target.pluginId == pluginId && it.target.key !in offeredKeys }
        .map { home ->
            PluginEntryRow(
                key = home.target.key,
                title = staleEntryTitle(home, plugins),
                environment = staleEntryEnvironment(home, environments),
                pinned = home.target.key in pinnedKeys,
                onHome = true,
                runnable = false,
            )
        }
    return live + stale
}

/** The detail page's boot switches for [pluginId], one per `onBoot` script and environment. */
@Composable
internal fun pluginBootRows(
    pluginId: String,
    offers: List<PluginBootOffer>,
    enabledKeys: Set<String>,
): List<PluginBootRow> = offers
    .filter { it.target.pluginId == pluginId }
    .map { offer ->
        PluginBootRow(
            key = offer.target.key,
            title = offer.title.resolve(),
            environment = offer.environment.displayName(),
            enabled = offer.target.key in enabledKeys,
        )
    }

/** The home page's plugin entry group, in the person's order; rows that stopped resolving say why. */
@Composable
internal fun homeEntryRows(
    homeEntries: List<PluginHomeEntry>,
    plugins: List<InstalledPlugin>,
    environments: List<LinuxEnvironment>,
): List<HomeEntryRow> = homeEntries.map { home ->
    when (val resolution = home.resolution) {
        is PluginEntryResolution.Ready -> HomeEntryRow(
            key = home.target.key,
            title = (shortcutFor(home.target, plugins)?.title ?: resolution.launch.title).resolve(),
            environment = resolution.launch.environment.displayName(),
            source = sourceOf(home, plugins),
        )
        is PluginEntryResolution.Invalid -> HomeEntryRow(
            key = home.target.key,
            title = staleEntryTitle(home, plugins),
            environment = staleEntryEnvironment(home, environments),
            source = sourceOf(home, plugins),
            unavailable = stringResource(entryInvalidReasonRes(resolution.reason)),
        )
    }
}

@Composable
private fun sourceOf(home: PluginHomeEntry, plugins: List<InstalledPlugin>): String? =
    plugins.firstOrNull { it.id == home.target.pluginId }?.let { pluginSourceText(it.manifest.name) }

/** The contribution id a target names inside its plugin's manifest. */
private val PluginEntryTarget.contributionId: String
    get() = when (this) {
        is PluginEntryTarget.TerminalAction -> actionId
        is PluginEntryTarget.EnvironmentAction -> actionId
        is PluginEntryTarget.Panel -> panelId
        is PluginEntryTarget.Page -> pageId
        is PluginEntryTarget.Boot -> contributionId
    }

private fun shortcutFor(target: PluginEntryTarget, plugins: List<InstalledPlugin>) =
    plugins.firstOrNull { it.id == target.pluginId }
        ?.manifest?.contributions?.shortcuts
        ?.firstOrNull { it.target == target.contributionId }

/**
 * A stale entry keeps the name it was added under while its plugin is still installed:
 * the shortcut's own title, else the plugin's. An uninstalled plugin leaves nothing to
 * name it by, so the reason stands in for the name.
 */
@Composable
private fun staleEntryTitle(home: PluginHomeEntry, plugins: List<InstalledPlugin>): String {
    val plugin = plugins.firstOrNull { it.id == home.target.pluginId }
    shortcutFor(home.target, plugins)?.let { return it.title.resolve() }
    plugin?.let { return it.manifest.name.resolve() }
    return stringResource(R.string.plugin_entry_plugin_missing)
}

@Composable
private fun staleEntryEnvironment(home: PluginHomeEntry, environments: List<LinuxEnvironment>): String =
    environments.firstOrNull { it.id == home.target.environmentId }?.displayName()
        ?: stringResource(R.string.plugin_entry_environment_missing)
