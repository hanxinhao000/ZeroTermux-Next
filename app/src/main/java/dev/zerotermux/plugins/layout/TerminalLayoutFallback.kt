package dev.zerotermux.plugins.layout

/**
 * Names one plugin layout the way terminal settings store a pick: "<plugin id>/<layout id>",
 * as the extra-keys layouts and color schemes already do.
 */
internal data class TerminalLayoutKey(val pluginId: String, val layoutId: String) {
    val key: String get() = "$pluginId/$layoutId"
}

/** Where an offered layout came from, which decides what a suspension keeps. */
internal enum class TerminalLayoutSource {
    /** A `terminalLayouts[].file` in the plugin's package. */
    Package,

    /** Pushed by the plugin's program through `surface/update`. */
    Program,
}

/** One layout a plugin offers now, checked as it arrived. */
internal data class TerminalLayoutOffer(val check: TerminalLayoutCheck, val source: TerminalLayoutSource)

/** Who paused a plugin's part in terminal.layout@1, as `region/suspended` says. */
internal enum class TerminalLayoutPause {
    /** The circuit breaker, after repeated failures. */
    Breaker,

    /** The person, for this session or for the whole region. */
    Person,
}

/** Why the terminal shows the default layout although the person picked a plugin's. */
internal sealed interface TerminalLayoutFallback {
    /** The offered layout fails its check; the first problem says why. */
    data class Invalid(val problems: List<TerminalLayoutProblem>) : TerminalLayoutFallback

    /**
     * The plugin offers no such layout here now: it is disabled, uninstalled or being updated,
     * its program's pushed data was cleared, or the program has not pushed it yet.
     */
    data object Unavailable : TerminalLayoutFallback

    /** The plugin's part in terminal.layout@1 is paused. */
    data class Paused(val by: TerminalLayoutPause) : TerminalLayoutFallback

    /**
     * Drawing the layout threw in the app's own code. [detail] names the error for the run
     * record; the person sees only that the app could not draw it.
     */
    data class DrawFailed(val detail: String) : TerminalLayoutFallback

    /** Repair mode always uses the default terminal. */
    data object RepairMode : TerminalLayoutFallback
}

/** What one session's terminal draws. */
internal sealed interface TerminalLayoutState {
    /** The person picked the default terminal. */
    data object Default : TerminalLayoutState

    data class Applied(val key: TerminalLayoutKey, val layout: TerminalLayout) : TerminalLayoutState

    /** The default terminal stands in for the picked layout [key] for [reason]. */
    data class FellBack(val key: TerminalLayoutKey, val reason: TerminalLayoutFallback) : TerminalLayoutState
}

/** Everything that can change which layout a session's terminal draws. */
internal sealed interface TerminalLayoutEvent {
    /** The person picked [key] in terminal settings, or the default when null; picking again retries. */
    data class Selected(val key: TerminalLayoutKey?) : TerminalLayoutEvent

    /** The plugin offers [offer] under [key] here, replacing what it offered there before. */
    data class Offered(val key: TerminalLayoutKey, val offer: TerminalLayoutOffer) : TerminalLayoutEvent

    /** The plugin no longer offers [key] here, such as after `surface/update` with `{}`. */
    data class Withdrawn(val key: TerminalLayoutKey) : TerminalLayoutEvent

    /**
     * [pluginId]'s pushed data is cleared (spec 3.4): its instance was paused after repeated
     * crashes, or its environment was deleted. Layouts from its package stay.
     */
    data class PushedCleared(val pluginId: String) : TerminalLayoutEvent

    /** [pluginId] offers nothing any more: disabled, uninstalled or being updated. */
    data class PluginGone(val pluginId: String) : TerminalLayoutEvent

    /** [pluginId]'s part in terminal.layout@1 is paused here (`region/suspended`). */
    data class Suspended(val pluginId: String, val by: TerminalLayoutPause) : TerminalLayoutEvent

    /** [pluginId]'s part is resumed (`region/resumed`); its program pushes its layouts again. */
    data class Resumed(val pluginId: String) : TerminalLayoutEvent

    /** Drawing [key] threw in the app's own code; [detail] goes to the run record. */
    data class DrawFailed(val key: TerminalLayoutKey, val detail: String) : TerminalLayoutEvent

    data class RepairModeChanged(val on: Boolean) : TerminalLayoutEvent
}

/**
 * Decides which layout one session's terminal draws, and why the default when it is not the
 * picked one (spec 6.3, RegionInvariant.LayoutFallsBack). The caller keeps one machine per
 * session and feeds it what applies there: the person's pick, offers scoped to the session's
 * environment or to the session, and suspensions of either scope. Immutable: [on] returns the
 * machine after an event, so a holder can swap it atomically and tests can replay sequences.
 *
 * A program that exits or times out changes nothing here: its last valid structure stays, and
 * the parts it fills show the host's own error state (spec 6.3, rule 2). A suspension hides the
 * plugin's layouts and drops the pushed ones (spec 5.10); a circuit-broken plugin therefore
 * falls back to the default. A layout that is absent or fails its check never took effect, so
 * the first usable version takes effect as the person asked. A layout the app failed to draw
 * stays replaced by the default until the person picks it again: bringing it back unasked
 * could repeat the failure in front of them.
 */
internal data class TerminalLayoutMachine(
    /** The person's pick; null is the default terminal. */
    val selected: TerminalLayoutKey? = null,
    val offers: Map<TerminalLayoutKey, TerminalLayoutOffer> = emptyMap(),
    val paused: Map<String, TerminalLayoutPause> = emptyMap(),
    /** A draw failure of [selected] while it was in effect; cleared only by picking again. */
    val failure: TerminalLayoutFallback.DrawFailed? = null,
    val repairMode: Boolean = false,
) {
    val state: TerminalLayoutState
        get() {
            val key = selected ?: return TerminalLayoutState.Default
            if (repairMode) return TerminalLayoutState.FellBack(key, TerminalLayoutFallback.RepairMode)
            paused[key.pluginId]?.let { return TerminalLayoutState.FellBack(key, TerminalLayoutFallback.Paused(it)) }
            failure?.let { return TerminalLayoutState.FellBack(key, it) }
            return when (val check = offers[key]?.check) {
                null -> TerminalLayoutState.FellBack(key, TerminalLayoutFallback.Unavailable)
                is TerminalLayoutCheck.Invalid -> TerminalLayoutState.FellBack(
                    key,
                    TerminalLayoutFallback.Invalid(check.problems),
                )
                is TerminalLayoutCheck.Valid -> TerminalLayoutState.Applied(key, check.layout)
            }
        }

    fun on(event: TerminalLayoutEvent): TerminalLayoutMachine = when (event) {
        is TerminalLayoutEvent.Selected -> copy(selected = event.key, failure = null)
        // The host refuses a paused plugin's pushes (-32010); its package layouts are re-read on load.
        is TerminalLayoutEvent.Offered -> if (event.key.pluginId in paused && event.offer.source == TerminalLayoutSource.Program) {
            this
        } else {
            copy(offers = offers + (event.key to event.offer))
        }
        is TerminalLayoutEvent.Withdrawn -> copy(offers = offers - event.key)
        is TerminalLayoutEvent.PushedCleared -> copy(offers = offers.withoutPushed(event.pluginId))
        is TerminalLayoutEvent.PluginGone -> copy(offers = offers.filterKeys { it.pluginId != event.pluginId })
        is TerminalLayoutEvent.Suspended -> copy(
            offers = offers.withoutPushed(event.pluginId),
            paused = paused + (event.pluginId to event.by),
        )
        is TerminalLayoutEvent.Resumed -> copy(paused = paused - event.pluginId)
        is TerminalLayoutEvent.DrawFailed -> {
            // A report about a layout no longer in effect (the person switched meanwhile) is stale.
            val inEffect = (state as? TerminalLayoutState.Applied)?.key
            if (inEffect == event.key) copy(failure = TerminalLayoutFallback.DrawFailed(event.detail)) else this
        }
        is TerminalLayoutEvent.RepairModeChanged -> copy(repairMode = event.on)
    }

    private fun Map<TerminalLayoutKey, TerminalLayoutOffer>.withoutPushed(pluginId: String) =
        filter { (key, offer) -> key.pluginId != pluginId || offer.source != TerminalLayoutSource.Program }
}
