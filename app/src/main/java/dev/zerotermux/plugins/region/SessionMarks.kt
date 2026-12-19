package dev.zerotermux.plugins.region

/**
 * What the terminal's plugin mark tells about one session (protocol 3, 6.10; plan E7): the
 * plugins that change it or read it, and what each does. Plain data, so the terminal page
 * takes it as a parameter and the app layer keeps it current.
 */
internal data class SessionPluginMarks(
    val entries: List<SessionPluginEntry> = emptyList(),
    /** A plugin reads what the terminal shows now; the mark's dot stays lit while this holds. */
    val reading: Boolean = false,
    /** Some plugin rewrote the session's output, so the original is kept apart and can be shown. */
    val outputRewritten: Boolean = false,
) {
    /** The mark shows whenever anything acts on the session. */
    val visible: Boolean get() = entries.isNotEmpty()

    /** The entries that change the session, not only read it. */
    val changing: List<SessionPluginEntry> get() = entries.filter { entry -> entry.actions.any { it !is SessionPluginAction.Reads } }
}

/** One plugin's part in a session; [paused] says the person held it back in this session. */
internal data class SessionPluginEntry(
    val pluginId: String,
    val actions: List<SessionPluginAction>,
    val paused: Boolean,
)

internal sealed interface SessionPluginAction {
    /** The session opened with arguments this plugin changed, or by this plugin's own means; [invocation] holds the trace. */
    data class Opened(val kind: CallMarkKind, val invocation: String) : SessionPluginAction

    /** The plugin changes the terminal through [region] (layout, gestures, keyboard, toolbar, decorations, rendering). */
    data class Changes(val region: RegionId) : SessionPluginAction

    data class InputRewritten(val count: Int) : SessionPluginAction

    data class InputCancelled(val count: Int) : SessionPluginAction

    data class OutputRewritten(val count: Int) : SessionPluginAction

    /** The plugin reads the terminal's content (`session.output@1` or `session.input@1`). */
    data object Reads : SessionPluginAction
}

