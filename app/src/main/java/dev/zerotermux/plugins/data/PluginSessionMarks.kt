package dev.zerotermux.plugins.data

import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.region.CallMark
import dev.zerotermux.plugins.region.CallMarkKind
import dev.zerotermux.plugins.region.RegionBehavior
import dev.zerotermux.plugins.region.RegionContracts
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.region.RegionRegistration
import dev.zerotermux.plugins.region.SessionPluginAction
import dev.zerotermux.plugins.region.SessionPluginEntry
import dev.zerotermux.plugins.region.SessionPluginMarks
import dev.zerotermux.plugins.region.SessionStreamDirection

/**
 * The regions that change how the terminal itself looks and behaves; a plugin in one of them
 * shows on the session's mark. The menu, keys, status and color regions only add things the
 * person sees as the plugin's own, so they are not part of it.
 */
private val TERMINAL_CHANGE_REGIONS: List<RegionId> = listOf(
    RegionContracts.TerminalLayout.id,
    RegionContracts.TerminalGesture.id,
    RegionContracts.TerminalKeyboard.id,
    RegionContracts.TerminalToolbar.id,
    RegionContracts.TerminalDecorations.id,
    RegionContracts.TerminalRender.id,
)

/**
 * Gathers [SessionPluginMarks] for [sessionId] in [environmentId]: who has a live link that
 * reaches the session, what the stream links did to it so far, how its opening was changed,
 * and who the person paused in it. A paused plugin stays listed, so the person can resume it.
 */
internal fun sessionPluginMarks(
    environmentId: Long,
    sessionId: Long,
    registry: PluginRegionRegistry,
    streams: PluginSessionStreams,
    callMarks: List<CallMark>,
    plugins: List<InstalledPlugin>,
): SessionPluginMarks {
    val enabled = plugins.filter { it.enabled }.mapTo(HashSet()) { it.id }
    fun links(region: RegionId): List<RegionRegistration> = registry.registrations(region).filter {
        it.pluginId in enabled && it.reaches(environmentId, sessionId)
    }
    val actions = LinkedHashMap<String, MutableList<SessionPluginAction>>()
    fun add(pluginId: String, action: SessionPluginAction) {
        actions.getOrPut(pluginId) { mutableListOf() } += action
    }
    callMarks.filter { it.region == RegionContracts.SessionOpen.id && it.sessionId == sessionId }.forEach { mark ->
        if (mark.kind == CallMarkKind.Blocked) return@forEach
        mark.plugins.forEach { add(it, SessionPluginAction.Opened(mark.kind, mark.invocation)) }
    }
    for (region in TERMINAL_CHANGE_REGIONS) {
        links(region).filter { link -> link.behaviors.any { it != RegionBehavior.Observe } }
            .forEach { add(it.pluginId, SessionPluginAction.Changes(region)) }
    }
    val counts = streams.counts(sessionId)
    counts.forEach { (pluginId, count) ->
        if (pluginId !in enabled) return@forEach
        if (count.inputRewritten > 0) add(pluginId, SessionPluginAction.InputRewritten(count.inputRewritten))
        if (count.inputCancelled > 0) add(pluginId, SessionPluginAction.InputCancelled(count.inputCancelled))
        if (count.outputRewritten > 0) add(pluginId, SessionPluginAction.OutputRewritten(count.outputRewritten))
    }
    // Reading the terminal's content: any link in the stream regions, whatever it does with it.
    val held = streams.suspensions.value
    val readers = SessionStreamDirection.entries.flatMap { direction ->
        links(direction.region).filter { link -> held.none { it.pluginId == link.pluginId && it.region == direction.region } }
    }.mapTo(LinkedHashSet()) { it.pluginId }
    readers.forEach { add(it, SessionPluginAction.Reads) }
    // Pausing keeps a plugin's registrations, so it stays listed with its pause for the person to lift.
    val paused = streams.sessionPauses.value.filter { it.sessionId == sessionId }.mapTo(HashSet()) { it.pluginId }
    val entries = (actions.keys + paused).distinct().map { id ->
        SessionPluginEntry(id, actions[id].orEmpty().ifEmpty { listOf(SessionPluginAction.Reads) }, id in paused)
    }
    return SessionPluginMarks(
        entries = entries,
        reading = readers.any { it !in paused },
        outputRewritten = counts.values.any { it.outputRewritten > 0 },
    )
}
