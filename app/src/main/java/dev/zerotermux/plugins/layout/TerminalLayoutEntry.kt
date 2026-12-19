package dev.zerotermux.plugins.layout

import dev.zerotermux.plugins.LocalizedText

/**
 * A terminal layout an enabled plugin's package offers (`terminalLayouts[]`), with the check
 * its file got when the plugin list was read. The person picks one in terminal settings.
 */
internal data class PluginTerminalLayoutEntry(
    val key: TerminalLayoutKey,
    val name: LocalizedText,
    val check: TerminalLayoutCheck,
)

/**
 * Which layout a terminal in one environment draws: the machine of spec 6.3 fed with what
 * holds there now. [entries] are the enabled plugins' offers, of which only those whose plugin
 * [appliesHere] count; [paused] are the plugins whose part in terminal.layout@1 is suspended;
 * [drawFailure] is what drawing the picked layout last threw, kept until the person picks again.
 */
internal fun terminalLayoutState(
    selected: TerminalLayoutKey?,
    entries: List<PluginTerminalLayoutEntry>,
    appliesHere: (String) -> Boolean,
    paused: Set<String>,
    drawFailure: String?,
    repairMode: Boolean,
): TerminalLayoutState {
    val offers = entries.filter { appliesHere(it.key.pluginId) }
        .associate { it.key to TerminalLayoutOffer(it.check, TerminalLayoutSource.Package) }
    var machine = TerminalLayoutMachine(
        selected = selected,
        offers = offers,
        paused = paused.associateWith { TerminalLayoutPause.Breaker },
        repairMode = repairMode,
    )
    if (selected != null && drawFailure != null) machine = machine.on(TerminalLayoutEvent.DrawFailed(selected, drawFailure))
    return machine.state
}

/** The app failed to draw the picked layout [key]; [detail] names the error for the run record. */
internal data class TerminalLayoutFailure(val key: TerminalLayoutKey, val detail: String)
