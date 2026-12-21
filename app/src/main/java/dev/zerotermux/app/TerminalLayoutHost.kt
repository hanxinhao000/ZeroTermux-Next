package dev.zerotermux.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.PluginPageOpen
import dev.zerotermux.plugins.ScriptFailureKind
import dev.zerotermux.plugins.TerminalAction
import dev.zerotermux.plugins.TerminalPluginAction
import dev.zerotermux.plugins.layout.PluginTerminalLayoutEntry
import dev.zerotermux.plugins.layout.TerminalInteraction
import dev.zerotermux.plugins.layout.TerminalInteractionChanges
import dev.zerotermux.plugins.layout.TerminalLayoutFailure
import dev.zerotermux.plugins.layout.TerminalLayoutKey
import dev.zerotermux.plugins.layout.TerminalLayoutState
import dev.zerotermux.plugins.layout.terminalLayoutState
import dev.zerotermux.plugins.region.RegionContracts
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.region.RegionSuspension
import dev.zerotermux.plugins.runs.HookTraceOutcome
import dev.zerotermux.plugins.uiTarget
import dev.zerotermux.settings.TerminalLayoutOption
import dev.zerotermux.plugins.ui.PluginPageSheet
import dev.zerotermux.plugins.ui.resolve

/** "<plugin id>/<layout id>" as stored by terminal settings, or null for anything else. */
internal fun parseTerminalLayoutKey(stored: String?): TerminalLayoutKey? {
    val value = stored ?: return null
    val pluginId = value.substringBefore('/', "")
    val layoutId = value.substringAfter('/', "")
    return if (pluginId.isEmpty() || layoutId.isEmpty()) null else TerminalLayoutKey(pluginId, layoutId)
}

/**
 * The layouts terminal settings offers, with why the picked one is not in effect. Settings is
 * not inside an environment, so a layout counts as offered when its plugin is enabled; a pick
 * whose plugin is gone stays listed so it can be seen and changed.
 */
@Composable
internal fun terminalLayoutOptions(
    selection: String?,
    entries: List<PluginTerminalLayoutEntry>,
    plugins: List<InstalledPlugin>,
    suspensions: List<RegionSuspension>,
    failure: TerminalLayoutFailure?,
    repairMode: Boolean,
): List<TerminalLayoutOption> {
    val state = terminalLayoutFor(selection, entries, plugins, null, suspensions, failure, repairMode)
    val fallback = (state as? TerminalLayoutState.FellBack)?.reason
    val options = entries.map { entry ->
        TerminalLayoutOption(entry.key.key, entry.name.resolve(), fallback.takeIf { entry.key.key == selection })
    }
    val missing = selection?.takeIf { picked -> options.none { it.key == picked } }
    return options + listOfNotNull(missing?.let { TerminalLayoutOption(it, null, fallback) })
}

/** The plugins whose part in terminal.layout@1 the breaker holds back. */
internal fun List<RegionSuspension>.layoutPaused(): Set<String> =
    filter { it.region == RegionContracts.TerminalLayout.id }.mapTo(HashSet()) { it.pluginId }

/** What a terminal in [environment] draws for the person's pick [selection]. */
internal fun terminalLayoutFor(
    selection: String?,
    entries: List<PluginTerminalLayoutEntry>,
    plugins: List<InstalledPlugin>,
    environment: LinuxEnvironment?,
    suspensions: List<RegionSuspension>,
    failure: TerminalLayoutFailure?,
    repairMode: Boolean,
): TerminalLayoutState {
    val selected = parseTerminalLayoutKey(selection)
    return terminalLayoutState(
        selected = selected,
        entries = entries,
        // Without an environment (terminal settings) a layout counts while its plugin is enabled.
        appliesHere = { id ->
            plugins.any { it.id == id && it.enabled && (environment == null || it.appliesTo(environment)) }
        },
        paused = suspensions.layoutPaused(),
        drawFailure = failure?.takeIf { it.key == selected }?.detail,
        repairMode = repairMode,
    )
}

/**
 * The enabled plugins' gesture, key, toolbar and decoration changes for a terminal in [environment].
 * [ordered] gives each region's plugins in chain order, outermost first (the person's order,
 * then install time); they apply innermost first, so the outermost wins a conflict. A plugin
 * held back in a region, by the breaker or by the person, contributes nothing there.
 */
internal fun terminalInteractionFor(
    plugins: List<InstalledPlugin>,
    environment: LinuxEnvironment?,
    suspensions: List<RegionSuspension>,
    ordered: (RegionId, List<InstalledPlugin>) -> List<InstalledPlugin>,
): TerminalInteraction {
    val applicable = plugins.filter { it.enabled && (environment == null || it.appliesTo(environment)) }
    fun changes(region: RegionId) = ordered(region, applicable.filter { plugin ->
        suspensions.none { it.pluginId == plugin.id && it.region == region }
    }).asReversed().map { plugin ->
        val contributions = plugin.manifest.contributions
        TerminalInteractionChanges(
            plugin.id, contributions.terminalGestures, contributions.terminalKeyboard, contributions.terminalToolbar,
            contributions.terminalDecorations,
        )
    }
    return TerminalInteraction.compose(
        gestures = changes(RegionContracts.TerminalGesture.id),
        keyboard = changes(RegionContracts.TerminalKeyboard.id),
        toolbar = changes(RegionContracts.TerminalToolbar.id),
        decorations = changes(RegionContracts.TerminalDecorations.id),
    )
}

/**
 * What a plugin changes in the terminal that "Restore default terminal" can put back: the
 * picked layout and key layout (selections the person made) and the regions where its
 * contributions apply on their own, each until the plugin is held back there.
 */
internal data class TerminalChanges(
    val layout: Boolean,
    val keyLayout: Boolean,
    val regions: List<RegionId>,
) {
    val any: Boolean get() = layout || keyLayout || regions.isNotEmpty()
}

/** The regions whose contributions change the terminal without the person picking them. */
private fun InstalledPlugin.terminalRegions(): List<RegionId> {
    val contributions = manifest.contributions
    return listOfNotNull(
        RegionContracts.TerminalGesture.id.takeIf { contributions.terminalGestures != null },
        RegionContracts.TerminalKeyboard.id.takeIf { contributions.terminalKeyboard != null },
        RegionContracts.TerminalToolbar.id.takeIf { contributions.terminalToolbar != null },
        RegionContracts.TerminalDecorations.id.takeIf { contributions.terminalDecorations.isNotEmpty() },
    )
}

/**
 * Where [plugin] changes the terminal now. Picks count whether or not the plugin is enabled,
 * as the settings page keeps showing them; contributions count only while the plugin is
 * enabled and not held back in their region.
 */
internal fun terminalChangesOf(
    plugin: InstalledPlugin,
    layoutSelection: String?,
    keySelection: String?,
    suspensions: List<RegionSuspension>,
): TerminalChanges = TerminalChanges(
    layout = parseTerminalLayoutKey(layoutSelection)?.pluginId == plugin.id,
    keyLayout = keySelection?.substringBefore('/', "") == plugin.id,
    regions = if (plugin.enabled) {
        plugin.terminalRegions().filter { region -> suspensions.none { it.pluginId == plugin.id && it.region == region } }
    } else {
        emptyList()
    },
)

/** A gesture, key or toolbar item's run-action or open-page as the request a menu entry makes. */
internal fun TerminalAction.request(
    pluginId: String,
    plugins: List<InstalledPlugin>,
    actions: List<TerminalPluginAction>,
    environment: LinuxEnvironment,
): PluginActionRequest? = when (this) {
    is TerminalAction.RunAction ->
        actions.firstOrNull { it.plugin.id == pluginId && it.action.id == target }?.request(environment)
    is TerminalAction.OpenPage -> plugins.firstOrNull { it.id == pluginId }?.let { plugin ->
        plugin.manifest.uiTarget(target)?.let { ui ->
            PluginActionRequest(plugin, environment, "page:$target", plugin.manifest.name, null, null, ui)
        }
    }
    is TerminalAction.SendText, is TerminalAction.HostCommand -> null
}

/**
 * A page node of the picked layout, drawn in place by the page renderer and loaded once per
 * session. How each load ends counts in terminal.layout@1: a script that fails or times out
 * shows the page's own error state, and enough of them in a row suspend the plugin's part, so
 * the default terminal comes back (spec 6.3, rule 2).
 */
@Composable
internal fun TerminalLayoutPage(
    model: PrototypeViewModel,
    plugin: InstalledPlugin,
    page: String,
    environment: LinuxEnvironment,
    profile: RuntimeProfile?,
    sessionKey: String,
    modifier: Modifier,
) {
    val start = plugin.manifest.uiTarget(page) ?: return
    val pending = remember(plugin.id, page) { PluginPendingChanges() }
    // Closing the first entry reopens it: the node has nothing else to show.
    var opened by remember(plugin.id, page) { mutableIntStateOf(0) }
    key(plugin.id, page, sessionKey, opened) {
        PluginPageSheet(
            pluginId = plugin.id,
            start = start,
            resolve = plugin.manifest::uiTarget,
            open = { target, onEvent ->
                model.openPluginTarget(plugin, target, environment, profile, onEvent).also { result ->
                    val outcome = when {
                        result is PluginPageOpen.Failed && result.kind == ScriptFailureKind.Timeout -> HookTraceOutcome.Timeout
                        result is PluginPageOpen.Failed && result.failure != null -> HookTraceOutcome.Failed
                        else -> HookTraceOutcome.ModifyResult
                    }
                    model.observeTerminalLayout(plugin.id, outcome)
                }
            },
            send = { target, component, values, row, onEvent ->
                model.sendPluginTarget(plugin, target, environment, profile, component, values, row, onEvent)
            },
            onApply = { pending.apply = it },
            onEnvironment = { change -> pending.requestEnvironment(model, plugin, environment, change) },
            onDismiss = { opened++ },
            embedded = true,
            modifier = modifier,
        )
    }
    PluginPendingChangesDialogs(pending, plugin.manifest.name.resolve(), model)
}
