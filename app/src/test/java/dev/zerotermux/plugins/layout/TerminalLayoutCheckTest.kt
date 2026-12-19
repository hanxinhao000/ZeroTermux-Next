package dev.zerotermux.plugins.layout

import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.layout.TerminalLayoutProblem.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/** The drawing rules (spec 6.2, rules 2 to 6) on trees built in code, as the default terminal will be. */
class TerminalLayoutCheckTest {

    private var next = 0
    private fun id() = "n${next++}"

    private fun leaf(element: LayoutElement, id: String = id(), weight: Float? = null) = LayoutLeaf(element, id, weight)
    private fun column(vararg children: LayoutNode, id: String = id()) = LayoutContainer(LayoutContainerKind.Column, id, children.toList())
    private fun row(vararg children: LayoutNode, id: String = id()) = LayoutContainer(LayoutContainerKind.Row, id, children.toList())
    private fun tabs(vararg nodes: LayoutNode, id: String = id()) =
        LayoutTabs(id, nodes.map { LayoutTab(LocalizedText(mapOf("en" to "Tab")), it) })

    private val terminal get() = leaf(LayoutElement.Terminal)

    private fun problems(portrait: LayoutNode, landscape: LayoutNode? = null) =
        TerminalLayout(portrait, landscape).drawingProblems()

    private fun problem(kind: Kind, path: String) = TerminalLayoutProblem(kind, path)

    @Test
    fun `a layout with one terminal and nothing else required can be drawn`() {
        assertEquals(emptyList<TerminalLayoutProblem>(), problems(terminal))
        assertEquals(emptyList<TerminalLayoutProblem>(), problems(column(terminal, leaf(LayoutElement.Keys(followKeyboard = true)))))
    }

    @Test
    fun `each tree has exactly one terminal`() {
        assertEquals(listOf(problem(Kind.NoTerminal, "portrait")), problems(column(leaf(LayoutElement.Toolbar))))
        assertEquals(listOf(problem(Kind.NoTerminal, "landscape")), problems(terminal, row(leaf(LayoutElement.Toolbar))))
        assertEquals(
            listOf(problem(Kind.ExtraTerminal, "portrait.children[1].children[0]")),
            problems(column(terminal, row(terminal))),
        )
    }

    @Test
    fun `the terminal stays outside tab sets, however deep`() {
        assertEquals(
            listOf(problem(Kind.TerminalInTabs, "portrait.children[1].children[0].children[0]")),
            problems(column(leaf(LayoutElement.Toolbar), tabs(column(terminal)))),
        )
        assertEquals(emptyList<TerminalLayoutProblem>(), problems(row(terminal, tabs(leaf(LayoutElement.PluginPage("a")), leaf(LayoutElement.StatusLines)))))
    }

    @Test
    fun `parts of the terminal page and plugin pages appear once per tree, spacers freely`() {
        assertEquals(
            listOf(
                problem(Kind.RepeatedElement, "portrait.children[2]"),
                problem(Kind.RepeatedElement, "portrait.children[4].children[0]"),
                problem(Kind.RepeatedElement, "portrait.children[6]"),
            ),
            problems(
                column(
                    leaf(LayoutElement.Toolbar),
                    terminal,
                    leaf(LayoutElement.Toolbar),
                    leaf(LayoutElement.Keys()),
                    row(leaf(LayoutElement.Keys(followKeyboard = false))),
                    leaf(LayoutElement.PluginPage("a")),
                    leaf(LayoutElement.PluginPage("a")),
                    leaf(LayoutElement.PluginPage("b")),
                    leaf(LayoutElement.Spacer),
                    leaf(LayoutElement.Spacer),
                ),
            ),
        )
        assertEquals(
            "the two trees are separate",
            emptyList<TerminalLayoutProblem>(),
            problems(column(terminal, leaf(LayoutElement.Toolbar, "bar")), row(terminal, leaf(LayoutElement.Toolbar, "bar"))),
        )
    }

    @Test
    fun `keys that follow the keyboard are the last child of a column`() {
        val follow = LayoutElement.Keys(followKeyboard = true)
        assertEquals(listOf(problem(Kind.KeysNotLast, "portrait.children[0]")), problems(column(leaf(follow), terminal)))
        assertEquals(listOf(problem(Kind.KeysNotLast, "portrait.children[1]")), problems(row(terminal, leaf(follow))))
        assertEquals(listOf(problem(Kind.KeysNotLast, "portrait.children[1].children[0]")), problems(column(terminal, tabs(leaf(follow)))))
        assertEquals(
            "a whole tree has no column around it",
            listOf(problem(Kind.KeysNotLast, "landscape"), problem(Kind.NoTerminal, "landscape")),
            problems(column(terminal), leaf(follow)),
        )
        assertEquals(emptyList<TerminalLayoutProblem>(), problems(row(column(terminal, leaf(follow)), leaf(LayoutElement.PluginPage("a")))))
        assertEquals(
            "keys that stay put may sit anywhere",
            emptyList<TerminalLayoutProblem>(),
            problems(column(leaf(LayoutElement.Keys()), terminal)),
        )
    }

    @Test
    fun `child counts stay within the limits`() {
        assertEquals(listOf(problem(Kind.InvalidChildCount, "portrait.children[1].children")), problems(column(terminal, row())))
        val seventeen = Array<LayoutNode>(MAX_LINE_CHILDREN) { leaf(LayoutElement.Spacer) }
        assertEquals(listOf(problem(Kind.InvalidChildCount, "portrait.children")), problems(column(terminal, *seventeen)))
        assertEquals(emptyList<TerminalLayoutProblem>(), problems(column(terminal, *seventeen.copyOf(MAX_LINE_CHILDREN - 1).requireNoNulls())))
        assertEquals(listOf(problem(Kind.InvalidChildCount, "portrait.children[1].children")), problems(row(terminal, tabs())))
        val nine = Array<LayoutNode>(MAX_TABS + 1) { leaf(LayoutElement.Spacer) }
        assertEquals(listOf(problem(Kind.InvalidChildCount, "portrait.children[1].children")), problems(row(terminal, tabs(*nine))))
    }

    /** A terminal inside columns, [depth] nodes deep counting the terminal. */
    private fun nested(depth: Int): LayoutNode = (1 until depth).fold<Int, LayoutNode>(terminal) { inner, _ -> column(inner) }

    @Test
    fun `a tree nests at most 8 deep`() {
        assertEquals(emptyList<TerminalLayoutProblem>(), problems(nested(MAX_LAYOUT_DEPTH)))
        val path = "portrait" + ".children[0]".repeat(MAX_LAYOUT_DEPTH)
        assertEquals(listOf(problem(Kind.TooDeep, path)), problems(nested(MAX_LAYOUT_DEPTH + 1)))
        assertEquals("reported once, at the first level too deep", 1, problems(nested(MAX_LAYOUT_DEPTH + 3)).size)
    }

    @Test
    fun `a tree has at most 64 nodes, counted in reading order`() {
        // A column of 4 rows of 16 spacers, the terminal among them: 1 + 4 + 64 nodes.
        val rows = (0 until 4).map { r ->
            row(*Array(MAX_LINE_CHILDREN) { c -> if (r == 0 && c == 0) terminal else leaf(LayoutElement.Spacer) })
        }
        val result = problems(column(*rows.toTypedArray()))
        assertEquals(listOf(problem(Kind.TooManyNodes, "portrait.children[3].children[11]")), result)
        val fits = (0 until 3).map { r ->
            row(*Array(MAX_LINE_CHILDREN) { c -> if (r == 0 && c == 0) terminal else leaf(LayoutElement.Spacer) })
        } + row(*Array(MAX_LAYOUT_NODES - 1 - 4 - 3 * MAX_LINE_CHILDREN) { leaf(LayoutElement.Spacer) })
        assertEquals(emptyList<TerminalLayoutProblem>(), problems(column(*fits.toTypedArray())))
    }

    @Test
    fun `ids are unique within a tree`() {
        assertEquals(
            listOf(problem(Kind.DuplicateId, "portrait.children[1].id")),
            problems(column(terminal, leaf(LayoutElement.Toolbar, "root"), id = "root")),
        )
    }

    @Test
    fun `an id in both trees names the same kind of node`() {
        assertEquals(
            "a column may turn into a row, as the spec's own example does",
            emptyList<TerminalLayoutProblem>(),
            problems(column(terminal, id = "root"), row(terminal, id = "root")),
        )
        assertEquals(
            listOf(problem(Kind.IdKindMismatch, "landscape.children[1].id")),
            problems(column(terminal, leaf(LayoutElement.Toolbar, "x")), row(terminal, leaf(LayoutElement.StatusLines, "x"))),
        )
        assertEquals(
            listOf(problem(Kind.IdKindMismatch, "landscape.children[1].id")),
            problems(column(terminal, leaf(LayoutElement.PluginPage("a"), "p")), row(terminal, leaf(LayoutElement.PluginPage("b"), "p"))),
        )
        assertEquals(
            listOf(problem(Kind.IdKindMismatch, "landscape.children[1].id")),
            problems(column(terminal, tabs(leaf(LayoutElement.Toolbar), id = "side")), row(terminal, column(leaf(LayoutElement.Toolbar), id = "side"))),
        )
        assertEquals(
            "whether keys follow the keyboard may differ by orientation",
            emptyList<TerminalLayoutProblem>(),
            problems(column(terminal, leaf(LayoutElement.Keys(true), "k")), row(terminal, leaf(LayoutElement.Keys(false), "k"))),
        )
    }

    @Test
    fun `nodes refuse values a reader would have rejected`() {
        assertThrows(IllegalArgumentException::class.java) { LayoutLeaf(LayoutElement.Terminal, "Term") }
        assertThrows(IllegalArgumentException::class.java) { LayoutLeaf(LayoutElement.Terminal, "t", weight = 0f) }
        assertThrows(IllegalArgumentException::class.java) { LayoutContainer(LayoutContainerKind.Row, "r", emptyList(), weight = 101f) }
        assertThrows(IllegalArgumentException::class.java) { TerminalLayoutCheck.Invalid(emptyList()) }
    }

    @Test
    fun `what has no natural size is drawn with a weight of 1, a spacer only with its own`() {
        assertEquals(1f, terminal.drawnWeight)
        assertEquals(1f, leaf(LayoutElement.PluginPage("a")).drawnWeight)
        assertEquals(1f, column(leaf(LayoutElement.Toolbar), row(terminal)).drawnWeight)
        assertEquals(1f, tabs(leaf(LayoutElement.PluginPage("a"))).drawnWeight)
        assertNull(leaf(LayoutElement.Toolbar).drawnWeight)
        assertNull(leaf(LayoutElement.Spacer).drawnWeight)
        assertEquals(2f, leaf(LayoutElement.Spacer, weight = 2f).drawnWeight)
        assertEquals(0.25f, leaf(LayoutElement.Terminal, weight = 0.25f).drawnWeight)
    }
}
