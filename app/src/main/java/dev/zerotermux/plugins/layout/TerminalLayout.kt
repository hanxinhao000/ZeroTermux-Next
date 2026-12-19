package dev.zerotermux.plugins.layout

import dev.zerotermux.plugins.LocalizedText

/** The document format terminal.layout@1 carries its layouts in; doc/schema/terminal-layout.schema.json. */
internal const val TERMINAL_LAYOUT_FORMAT = "terminal-layout@1"

/**
 * A terminal layout a plugin offers (protocol 3 spec 6.1): one tree of host nodes for portrait
 * and optionally another for landscape, which the app draws with its own components, so the
 * theme, transitions, text size, line breaking and the screen reader stay the app's. Leaves
 * are the terminal page's own parts, each filled from its own region, and the plugin's own
 * pages. A layout takes effect only after the person picks it and it passes
 * [drawingProblems], which asks only whether it can be drawn (E4: no button is required).
 *
 * The AI bar with its command confirmation, the MCP confirmation and the marks telling the
 * person a plugin changes the session are not nodes: the host draws them over any layout
 * (spec 6.4, E3, E7). Layouts are JSON trees, so they cannot contain cycles.
 */
internal data class TerminalLayout(val portrait: LayoutNode, val landscape: LayoutNode? = null) {
    /** The tree to draw: the landscape one in landscape when there is one, else the portrait one. */
    fun treeFor(landscape: Boolean): LayoutNode = if (landscape) this.landscape ?: portrait else portrait
}

/** One node of a layout tree. */
internal sealed interface LayoutNode {
    /**
     * Unique within its tree. Nodes with the same id in the two trees are the same node, so
     * turning the device keeps its state, such as the chosen tab.
     */
    val id: String

    /**
     * The node's share of the room its unweighted siblings leave along the parent's axis;
     * null takes its natural size ([drawnWeight] resolves what has none).
     */
    val weight: Float?
}

/**
 * [children] placed along one axis in their listed order, which is also the order the screen
 * reader follows, so what is read never departs from what is seen.
 */
internal data class LayoutContainer(
    val kind: LayoutContainerKind,
    override val id: String,
    val children: List<LayoutNode>,
    override val weight: Float? = null,
) : LayoutNode {
    init {
        requireNodeValues(id, weight)
    }
}

internal enum class LayoutContainerKind(val wireName: String) {
    /** Top to bottom. */
    Column("column"),

    /** Start to end; mirrored in right-to-left languages. */
    Row("row"),
}

/**
 * One [LayoutTab] shown at a time under a tab strip the host draws; each session remembers its
 * chosen tab. The terminal never sits inside one, since it must stay composed.
 */
internal data class LayoutTabs(
    override val id: String,
    val tabs: List<LayoutTab>,
    override val weight: Float? = null,
) : LayoutNode {
    init {
        requireNodeValues(id, weight)
    }
}

/** A tab: [label] names it on the strip and to the screen reader. */
internal data class LayoutTab(val label: LocalizedText, val node: LayoutNode)

internal data class LayoutLeaf(
    val element: LayoutElement,
    override val id: String,
    override val weight: Float? = null,
) : LayoutNode {
    init {
        requireNodeValues(id, weight)
    }
}

/** What a [LayoutLeaf] draws; everything but [PluginPage] is the terminal page's own. */
internal sealed interface LayoutElement {
    /**
     * The current session's terminal view, with its ended-session bar and the AI and MCP
     * command marks the host draws inside it.
     */
    data object Terminal : LayoutElement

    /** The toolbar: the app's own items as terminal.toolbar@1 composes them with the plugins'. */
    data object Toolbar : LayoutElement

    /** The sessions as tabs. */
    data object SessionTabs : LayoutElement

    /** The terminal.status@1 lines. */
    data object StatusLines : LayoutElement

    /**
     * The extra keys: the selected layout and the keys terminal.keys@1 appends. With
     * [followKeyboard] they ride on the soft keyboard as in the default terminal, which only
     * the last child of a column can do.
     */
    data class Keys(val followKeyboard: Boolean = false) : LayoutElement

    /**
     * One of the plugin's own pages or panels, drawn in place by the app's page renderer and
     * filled by the page's script or program.
     */
    data class PluginPage(val page: String) : LayoutElement

    /** Empty space; it takes room only with a weight. */
    data object Spacer : LayoutElement
}

/** The node types of the format, by the `type` a document writes. */
internal object LayoutNodeTypes {
    val containers: Map<String, LayoutContainerKind> = LayoutContainerKind.entries.associateBy { it.wireName }

    const val TABS = "tabs"

    /** Leaves with no fields of their own. */
    val plainLeaves: Map<String, LayoutElement> = mapOf(
        "terminal" to LayoutElement.Terminal,
        "toolbar" to LayoutElement.Toolbar,
        "sessionTabs" to LayoutElement.SessionTabs,
        "statusLines" to LayoutElement.StatusLines,
        "spacer" to LayoutElement.Spacer,
    )

    const val KEYS = "keys"
    const val PLUGIN_PAGE = "pluginPage"

    /** Every type, in the order the schema lists them. */
    val all: List<String> = containers.keys.toList() + TABS + plainLeaves.keys + KEYS + PLUGIN_PAGE
}

/** Most a weight may be. */
internal const val MAX_LAYOUT_WEIGHT = 100f

private val NODE_ID = Regex("[a-z0-9_-]{1,64}")

internal fun isLayoutNodeId(value: String): Boolean = NODE_ID.matches(value)

internal fun isLayoutWeight(value: Float): Boolean = value > 0f && value <= MAX_LAYOUT_WEIGHT

/** Value rules a reader checks before building a node, so code building one wrongly fails at once. */
private fun requireNodeValues(id: String, weight: Float?) {
    require(isLayoutNodeId(id)) { "invalid layout node id: $id" }
    require(weight == null || isLayoutWeight(weight)) { "invalid layout weight: $weight" }
}

/** A container's children, and a tab set's tab nodes, in order; none for a leaf. */
internal val LayoutNode.childNodes: List<LayoutNode>
    get() = when (this) {
        is LayoutContainer -> children
        is LayoutTabs -> tabs.map { it.node }
        is LayoutLeaf -> emptyList()
    }

/**
 * The weight the node is drawn with, null for its natural size: its own weight, or 1 for what
 * has no natural size. The terminal and pages fill whatever they get, and so does anything
 * holding one, since a container is as large as its largest child; without this a terminal
 * written without a weight would take the whole column and push the nodes after it out of
 * sight. A spacer has no length of its own and takes room only with a weight.
 */
internal val LayoutNode.drawnWeight: Float?
    get() = weight ?: if (hasNoNaturalSize()) 1f else null

private fun LayoutNode.hasNoNaturalSize(): Boolean = when (this) {
    is LayoutLeaf -> element == LayoutElement.Terminal || element is LayoutElement.PluginPage
    else -> childNodes.any { it.hasNoNaturalSize() }
}
