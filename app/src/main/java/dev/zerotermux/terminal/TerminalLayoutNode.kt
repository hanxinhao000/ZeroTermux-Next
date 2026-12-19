package dev.zerotermux.terminal

import dev.zerotermux.plugins.LocalizedText

/**
 * The terminal page's workspace as a tree of the app's own elements: containers stack their
 * children, and each leaf is one element the page already has. The default terminal is the tree
 * in [DefaultTerminalLayout]; a layout chosen later replaces the tree as a whole and is drawn by
 * the same renderer ([TerminalLayout]), so the elements, their transitions and their screen
 * reader names stay the app's.
 */
internal sealed interface TerminalLayoutNode {
    /**
     * False folds the node away while it stays composed, so a hidden element keeps its state and
     * a hidden terminal keeps its session view; true unfolds it again. The top bar folding away
     * is such a change.
     */
    val visible: Boolean

    /**
     * The node's share of the room its unweighted siblings leave along its container's axis;
     * null takes its natural size, or a share of 1 for a node that [fills].
     */
    val weight: Float?

    /** Children top to bottom; a child that fills ([fills]) takes the height the others leave. */
    data class Column(
        val children: List<TerminalLayoutNode>,
        override val visible: Boolean = true,
        override val weight: Float? = null,
    ) : TerminalLayoutNode

    /** Children side by side; a child that fills takes the width the others leave. */
    data class Row(
        val children: List<TerminalLayoutNode>,
        override val visible: Boolean = true,
        override val weight: Float? = null,
    ) : TerminalLayoutNode

    /**
     * One of [tabs] at a time under a tab strip; each session remembers its tab by [id]. A
     * plugin layout's tab set; the terminal never sits in one, since it must stay composed.
     */
    data class Tabs(
        val id: String,
        val tabs: List<Tab>,
        override val visible: Boolean = true,
        override val weight: Float? = null,
    ) : TerminalLayoutNode

    /** A tab: [label] names it on the strip and to the screen reader. */
    data class Tab(val label: LocalizedText, val node: TerminalLayoutNode)

    /**
     * The part of the page above the soft keyboard. [content] keeps its height while the keyboard
     * slides and resizes once it settles, so the terminal does not reflow on every frame; [keys]
     * ride on the keyboard's top edge frame by frame. A plain column cannot do both.
     */
    data class KeyboardDock(
        val content: TerminalLayoutNode,
        val keys: ExtraKeys?,
        override val visible: Boolean = true,
        override val weight: Float? = null,
    ) : TerminalLayoutNode

    /** One element of the page. */
    sealed interface Leaf : TerminalLayoutNode

    /** The bar at the top of the page, with [items] in reading order. */
    data class TopBar(val items: List<TopBarItem>, override val visible: Boolean = true, override val weight: Float? = null) : Leaf

    /** The status lines this session's plugins publish. */
    data class PluginStatus(override val visible: Boolean = true, override val weight: Float? = null) : Leaf

    /** The session tabs, for windows wide enough to show them. */
    data class SessionTabs(override val visible: Boolean = true, override val weight: Float? = null) : Leaf

    /** The current session's terminal; the page keeps one instance per session wherever the node sits. */
    data class TerminalView(override val visible: Boolean = true, override val weight: Float? = null) : Leaf

    /** What the session's link or process says: a connection bar, or that the session ended. */
    data class SessionState(override val visible: Boolean = true, override val weight: Float? = null) : Leaf

    /** The AI's bar while it operates the session. */
    data class AgentBar(override val visible: Boolean = true, override val weight: Float? = null) : Leaf

    /** The extra keys rows, with the soft keyboard toggle. */
    data class ExtraKeys(override val visible: Boolean = true, override val weight: Float? = null) : Leaf

    /** One of [pluginId]'s pages or panels, drawn in place by the app's page renderer. */
    data class PluginPage(
        val pluginId: String,
        val page: String,
        override val visible: Boolean = true,
        override val weight: Float? = null,
    ) : Leaf

    /** Empty space; it takes room only with a weight. */
    data class Spacer(override val visible: Boolean = true, override val weight: Float? = null) : Leaf
}

/**
 * The top bar's items. Each shows only when it can act; the bar decides that, not the layout.
 * [toolbarId] is the name terminal.toolbar@1 removes and moves the item by.
 */
internal enum class TopBarItem(val toolbarId: String) {
    Back("back"),

    /** The environment's mark, name, session and folder; the session tabs in a short landscape window. */
    Title("title"),

    /** The soft keyboard toggle, while a hardware keyboard replaces the extra keys. */
    KeyboardToggle("keyboard"),

    /** Opens the sessions sheet, while no session tabs are on screen. */
    Sessions("sessions"),

    /** Opens the AI conversation sheet, while the assistant has a connection. */
    Ai("ai"),
    Paste("paste"),
    More("menu"),
    ;

    companion object {
        fun ofToolbarId(id: String): TopBarItem? = entries.firstOrNull { it.toolbarId == id }
    }
}

/** The terminal as it has always looked: top bar, plugin status, session tabs, then the keyboard dock. */
internal val DefaultTerminalLayout: TerminalLayoutNode = TerminalLayoutNode.Column(
    listOf(
        TerminalLayoutNode.TopBar(
            listOf(
                TopBarItem.Back,
                TopBarItem.Title,
                TopBarItem.KeyboardToggle,
                TopBarItem.Sessions,
                TopBarItem.Ai,
                TopBarItem.Paste,
                TopBarItem.More,
            ),
        ),
        TerminalLayoutNode.PluginStatus(),
        TerminalLayoutNode.SessionTabs(),
        TerminalLayoutNode.KeyboardDock(
            content = TerminalLayoutNode.Column(
                listOf(
                    TerminalLayoutNode.TerminalView(),
                    TerminalLayoutNode.SessionState(),
                    TerminalLayoutNode.AgentBar(),
                ),
            ),
            keys = TerminalLayoutNode.ExtraKeys(),
        ),
    ),
)

/** Whether the node takes the space its siblings leave: the terminal does, and so does whatever holds it. */
internal val TerminalLayoutNode.fills: Boolean
    get() = when (this) {
        is TerminalLayoutNode.TerminalView, is TerminalLayoutNode.KeyboardDock -> true
        is TerminalLayoutNode.Column -> children.any { it.fills }
        is TerminalLayoutNode.Row -> children.any { it.fills }
        is TerminalLayoutNode.Tabs, is TerminalLayoutNode.Leaf -> false
    }

/** The leaves in reading order, which is also the order a screen reader moves through them. */
internal fun TerminalLayoutNode.leaves(): List<TerminalLayoutNode.Leaf> = when (this) {
    is TerminalLayoutNode.Leaf -> listOf(this)
    is TerminalLayoutNode.Column -> children.flatMap { it.leaves() }
    is TerminalLayoutNode.Row -> children.flatMap { it.leaves() }
    is TerminalLayoutNode.Tabs -> tabs.flatMap { it.node.leaves() }
    is TerminalLayoutNode.KeyboardDock -> content.leaves() + listOfNotNull(keys)
}

/**
 * The tree with the top bar and the session tabs folded away, the double tap's hidden state. It
 * uses the same fold as any hidden node, so the terminal resizes once when it settles.
 */
internal fun TerminalLayoutNode.withChromeHidden(): TerminalLayoutNode = when (this) {
    is TerminalLayoutNode.TopBar -> copy(visible = false)
    is TerminalLayoutNode.SessionTabs -> copy(visible = false)
    is TerminalLayoutNode.Column -> copy(children = children.map { it.withChromeHidden() })
    is TerminalLayoutNode.Row -> copy(children = children.map { it.withChromeHidden() })
    is TerminalLayoutNode.Tabs -> copy(tabs = tabs.map { it.copy(node = it.node.withChromeHidden()) })
    is TerminalLayoutNode.KeyboardDock -> copy(content = content.withChromeHidden())
    is TerminalLayoutNode.Leaf -> this
}
