package dev.zerotermux.plugins.layout

/** Most nodes one tree may have (spec 6.2). */
internal const val MAX_LAYOUT_NODES = 64

/** Deepest nesting one tree may have, counting its root as 1 (spec 6.2). */
internal const val MAX_LAYOUT_DEPTH = 8

/** Most children a column or row may have. */
internal const val MAX_LINE_CHILDREN = 16

/** Most tabs a tab set may have. */
internal const val MAX_TABS = 8

/**
 * Most problems one check reports; past it the layout is broken enough that more of them would
 * not help its author, and the run record stays readable.
 */
internal const val MAX_LAYOUT_PROBLEMS = 50

/** The ids of the offering plugin a layout may name: its page and panel ids, one id space. */
internal data class TerminalLayoutTargets(val pages: Set<String> = emptySet())

/** Whether a layout can take effect, and why not. */
internal sealed interface TerminalLayoutCheck {
    data class Valid(val layout: TerminalLayout) : TerminalLayoutCheck

    /** [problems] is never empty; the first is the one to tell the person. */
    data class Invalid(val problems: List<TerminalLayoutProblem>) : TerminalLayoutCheck {
        init {
            require(problems.isNotEmpty()) { "an invalid layout has a problem" }
        }
    }
}

/**
 * One reason a layout cannot take effect. [path] locates it in the document, such as
 * `landscape.children[1].children[0].label.en`; the empty string is the document itself. Each
 * [Kind] reads as one sentence in the "layout not in effect" explanation, and the path goes to
 * the run record and the install refusal (`InvalidLayout`) for the plugin's author.
 */
internal data class TerminalLayoutProblem(val kind: Kind, val path: String) {

    enum class Kind {
        // Reading the document (spec 6.2, rule 1 and the value rules of 6.1).

        /** The document is not one JSON value, or nests too deeply for the JSON reader. */
        InvalidJson,

        /** A value has the wrong JSON type, such as a node that is not an object or a null. */
        WrongType,

        /** A required key is absent: `format`, `portrait`, a node's `type` or `id`, `children`, `page`. */
        MissingField,

        /** A key the format does not have, style keys among them, or a label outside a tab set. */
        UnknownKey,

        /** `format` names a format this app does not read, such as a later version. */
        UnknownFormat,

        /** `type` names no node of this format. */
        UnknownNodeType,

        /** A node id is not 1 to 64 lowercase letters, digits, '-' or '_'. */
        InvalidId,

        /** A weight is not above 0 and at most [MAX_LAYOUT_WEIGHT]. */
        InvalidWeight,

        /** A tab has no label the screen reader can read: absent, or without a non-blank `en`. */
        MissingLabel,

        /** A plugin page names no page or panel the plugin declares. */
        UnknownTarget,

        // Whether the trees can be drawn (spec 6.2, rules 2 to 6).

        /** A tree nests deeper than [MAX_LAYOUT_DEPTH]. */
        TooDeep,

        /** A tree has more than [MAX_LAYOUT_NODES] nodes. */
        TooManyNodes,

        /** A column or row has no children or more than [MAX_LINE_CHILDREN]; a tab set none or more than [MAX_TABS]. */
        InvalidChildCount,

        /** Two nodes of one tree share an id. */
        DuplicateId,

        /**
         * One id names different kinds of node in the two trees. They count as the same node,
         * whose state carries over when the device turns, so they must be the same kind: both
         * columns or rows, both tab sets, or the same leaf (the same page for plugin pages).
         */
        IdKindMismatch,

        /** A tree has no terminal. */
        NoTerminal,

        /** A tree has a second terminal; the session has one view. */
        ExtraTerminal,

        /**
         * The terminal sits inside a tab set. It must stay composed whatever tab is chosen, so a
         * layout change never recreates the session's emulator or its screen reader node.
         */
        TerminalInTabs,

        /**
         * A part of the terminal page appears twice in one tree, or the same plugin page does.
         * The app keeps one state for each (the toolbar's open menu, the tab strip's scroll), and
         * the screen reader would read it twice. Only spacers may repeat.
         */
        RepeatedElement,

        /** Keys that follow the soft keyboard are not the last child of a column. */
        KeysNotLast,
    }
}

/**
 * Whether [this] layout can be drawn (spec 6.2, rules 2 to 6): in each tree exactly one
 * terminal, outside any tab set; no part of the terminal page and no plugin page twice; the
 * size limits; keys that follow the keyboard last in a column; and ids that mean one node.
 * Nothing else is required (E4). Covers a layout built in code, such as the default terminal,
 * as well as one read from a document.
 */
internal fun TerminalLayout.drawingProblems(): List<TerminalLayoutProblem> {
    val problems = mutableListOf<TerminalLayoutProblem>()
    val portraitIds = TreeCheck(PORTRAIT, problems).run(portrait)
    landscape?.let { tree ->
        TreeCheck(LANDSCAPE, problems).run(tree).forEach { (id, placed) ->
            val other = portraitIds[id] ?: return@forEach
            if (other.node.kindKey() != placed.node.kindKey()) {
                problems += TerminalLayoutProblem(TerminalLayoutProblem.Kind.IdKindMismatch, "${placed.path}.id")
            }
        }
    }
    return problems.take(MAX_LAYOUT_PROBLEMS)
}

/** Where a document's trees sit, the start of every path inside them. */
internal const val PORTRAIT = "portrait"
internal const val LANDSCAPE = "landscape"

/** The path of a node's child, in the same form problems report. */
internal fun childPath(parent: String, index: Int): String = "$parent.children[$index]"

private data class Placed(val node: LayoutNode, val path: String)

/** Walks one tree, reporting into [problems]; returns the first node of each id. */
private class TreeCheck(private val rootPath: String, private val problems: MutableList<TerminalLayoutProblem>) {
    private val ids = LinkedHashMap<String, Placed>()
    private val seen = HashSet<String>()
    private var nodes = 0
    private var terminals = 0

    private fun report(kind: TerminalLayoutProblem.Kind, path: String) {
        problems += TerminalLayoutProblem(kind, path)
    }

    fun run(root: LayoutNode): Map<String, Placed> {
        visit(root, rootPath, depth = 1, parent = null, last = true, inTabs = false)
        if (terminals == 0) report(TerminalLayoutProblem.Kind.NoTerminal, rootPath)
        return ids
    }

    private fun visit(node: LayoutNode, path: String, depth: Int, parent: LayoutNode?, last: Boolean, inTabs: Boolean) {
        if (++nodes == MAX_LAYOUT_NODES + 1) report(TerminalLayoutProblem.Kind.TooManyNodes, path)
        if (depth == MAX_LAYOUT_DEPTH + 1) report(TerminalLayoutProblem.Kind.TooDeep, path)
        if (ids.putIfAbsent(node.id, Placed(node, path)) != null) {
            report(TerminalLayoutProblem.Kind.DuplicateId, "$path.id")
        }
        when (node) {
            is LayoutLeaf -> visitLeaf(node, path, parent, last, inTabs)
            is LayoutContainer -> if (node.children.size !in 1..MAX_LINE_CHILDREN) {
                report(TerminalLayoutProblem.Kind.InvalidChildCount, "$path.children")
            }
            is LayoutTabs -> if (node.tabs.size !in 1..MAX_TABS) {
                report(TerminalLayoutProblem.Kind.InvalidChildCount, "$path.children")
            }
        }
        val children = node.childNodes
        children.forEachIndexed { index, child ->
            visit(child, childPath(path, index), depth + 1, node, index == children.lastIndex, inTabs || node is LayoutTabs)
        }
    }

    private fun visitLeaf(leaf: LayoutLeaf, path: String, parent: LayoutNode?, last: Boolean, inTabs: Boolean) {
        val element = leaf.element
        if (element == LayoutElement.Terminal) {
            if (++terminals > 1) report(TerminalLayoutProblem.Kind.ExtraTerminal, path)
            if (inTabs) report(TerminalLayoutProblem.Kind.TerminalInTabs, path)
        }
        val unique = element.uniqueKey()
        if (unique != null && !seen.add(unique)) report(TerminalLayoutProblem.Kind.RepeatedElement, path)
        if (element is LayoutElement.Keys && element.followKeyboard) {
            val inColumn = parent is LayoutContainer && parent.kind == LayoutContainerKind.Column
            if (!inColumn || !last) report(TerminalLayoutProblem.Kind.KeysNotLast, path)
        }
    }
}

/**
 * What may appear only once in a tree: each part of the terminal page by kind, each plugin page
 * by id. The terminal is left to its own rule; spacers repeat freely.
 */
private fun LayoutElement.uniqueKey(): String? = when (this) {
    LayoutElement.Terminal, LayoutElement.Spacer -> null
    LayoutElement.Toolbar -> "toolbar"
    LayoutElement.SessionTabs -> "sessionTabs"
    LayoutElement.StatusLines -> "statusLines"
    is LayoutElement.Keys -> "keys"
    is LayoutElement.PluginPage -> "pluginPage:$page"
}

/** What must agree between two nodes sharing an id across the trees. */
private fun LayoutNode.kindKey(): String = when (this) {
    is LayoutContainer -> "line"
    is LayoutTabs -> "tabs"
    is LayoutLeaf -> when (val element = element) {
        is LayoutElement.Keys -> "keys"
        is LayoutElement.PluginPage -> "pluginPage:${element.page}"
        else -> element.toString()
    }
}
