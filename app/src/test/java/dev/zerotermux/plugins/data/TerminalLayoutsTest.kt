package dev.zerotermux.plugins.data

import dev.zerotermux.plugins.layout.LayoutContainer
import dev.zerotermux.plugins.layout.LayoutContainerKind
import dev.zerotermux.plugins.layout.LayoutElement
import dev.zerotermux.plugins.layout.LayoutLeaf
import dev.zerotermux.plugins.layout.LayoutNode
import dev.zerotermux.plugins.layout.LayoutTabs
import dev.zerotermux.plugins.layout.MAX_LAYOUT_PROBLEMS
import dev.zerotermux.plugins.layout.TerminalLayout
import dev.zerotermux.plugins.layout.TerminalLayoutCheck
import dev.zerotermux.plugins.layout.TerminalLayoutProblem
import dev.zerotermux.plugins.layout.TerminalLayoutProblem.Kind
import dev.zerotermux.plugins.layout.TerminalLayoutTargets
import dev.zerotermux.plugins.layout.childNodes
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Reading layout documents: what the format accepts, and every way a document breaks it. */
class TerminalLayoutsTest {

    private val targets = TerminalLayoutTargets(pages = setOf("dashboard", "files"))

    private fun check(json: String): TerminalLayoutCheck = TerminalLayouts.check(json, targets)

    private fun valid(json: String): TerminalLayout = when (val result = check(json)) {
        is TerminalLayoutCheck.Valid -> result.layout
        is TerminalLayoutCheck.Invalid -> throw AssertionError("expected a valid layout, got ${result.problems}")
    }

    private fun problems(json: String): List<TerminalLayoutProblem> = when (val result = check(json)) {
        is TerminalLayoutCheck.Invalid -> result.problems
        is TerminalLayoutCheck.Valid -> throw AssertionError("expected an invalid layout, got ${result.layout}")
    }

    private fun assertOnly(kind: Kind, path: String, json: String) {
        assertEquals(listOf(TerminalLayoutProblem(kind, path)), problems(json))
    }

    /** A document whose portrait tree is a column holding a terminal and [nodes]. */
    private fun withTerminal(vararg nodes: String): String =
        document("""{"type":"column","id":"root","children":[{"type":"terminal","id":"term"}${nodes.joinToString("") { ",$it" }}]}""")

    private fun document(portrait: String, landscape: String? = null): String =
        """{"format":"terminal-layout@1","portrait":$portrait${landscape?.let { ",\"landscape\":$it" }.orEmpty()}}"""

    private fun LayoutNode.child(vararg indices: Int): LayoutNode = indices.fold(this) { node, index -> node.childNodes[index] }

    // Legal documents

    @Test
    fun `the default terminal reads as a layout`() {
        val layout = valid(DEFAULT_TERMINAL)
        val root = layout.portrait as LayoutContainer
        assertEquals(LayoutContainerKind.Column, root.kind)
        assertEquals(
            listOf(
                LayoutElement.Toolbar, LayoutElement.StatusLines, LayoutElement.SessionTabs,
                LayoutElement.Terminal, LayoutElement.Keys(followKeyboard = true),
            ),
            root.children.map { (it as LayoutLeaf).element },
        )
        assertNull(layout.landscape)
        assertSame("landscape draws the portrait tree when there is no other", root, layout.treeFor(landscape = true))
    }

    @Test
    fun `a bare terminal is a whole layout`() {
        assertEquals(TerminalLayout(LayoutLeaf(LayoutElement.Terminal, "t")), valid(document("""{"type":"terminal","id":"t"}""")))
    }

    @Test
    fun `both trees read, and each orientation draws its own`() {
        val layout = valid(
            document(
                """{"type":"terminal","id":"term"}""",
                """{"type":"row","id":"root","children":[{"type":"terminal","id":"term","weight":2},
                    {"type":"pluginPage","id":"side","page":"dashboard","weight":1}]}""",
            ),
        )
        assertEquals(LayoutLeaf(LayoutElement.Terminal, "term"), layout.treeFor(landscape = false))
        val landscape = layout.treeFor(landscape = true) as LayoutContainer
        assertEquals(LayoutContainerKind.Row, landscape.kind)
        assertEquals(2f, landscape.children[0].weight)
        assertEquals(LayoutLeaf(LayoutElement.PluginPage("dashboard"), "side", 1f), landscape.children[1])
    }

    @Test
    fun `tabs read with their labels`() {
        val layout = valid(
            withTerminal(
                """{"type":"tabs","id":"side","children":[
                    {"type":"pluginPage","id":"dash","page":"dashboard","label":{"en":"Dashboard","zh":"概览"}},
                    {"type":"statusLines","id":"status","label":{"EN":"Status"}}]}""",
            ),
        )
        val tabs = layout.portrait.child(1) as LayoutTabs
        assertEquals("概览", tabs.tabs[0].label.resolve("zh-CN"))
        assertEquals("Status", tabs.tabs[1].label.resolve("fr"))
        assertEquals(LayoutLeaf(LayoutElement.StatusLines, "status"), tabs.tabs[1].node)
    }

    @Test
    fun `every leaf type reads`() {
        val layout = valid(
            withTerminal(
                """{"type":"toolbar","id":"a"}""",
                """{"type":"sessionTabs","id":"b"}""",
                """{"type":"statusLines","id":"c"}""",
                """{"type":"spacer","id":"d","weight":0.5}""",
                """{"type":"pluginPage","id":"e","page":"files"}""",
                """{"type":"keys","id":"f","followKeyboard":false}""",
            ),
        )
        assertEquals(
            listOf(
                LayoutElement.Terminal, LayoutElement.Toolbar, LayoutElement.SessionTabs, LayoutElement.StatusLines,
                LayoutElement.Spacer, LayoutElement.PluginPage("files"), LayoutElement.Keys(followKeyboard = false),
            ),
            layout.portrait.childNodes.map { (it as LayoutLeaf).element },
        )
        assertEquals(0.5f, layout.portrait.child(4).weight)
    }

    @Test
    fun `weights written as whole or decimal numbers read`() {
        val layout = valid(withTerminal("""{"type":"spacer","id":"a","weight":100}""", """{"type":"spacer","id":"b","weight":1.0E-3}"""))
        assertEquals(100f, layout.portrait.child(1).weight)
        assertEquals(0.001f, layout.portrait.child(2).weight)
    }

    @Test
    fun `a tree that arrived inside a message is checked the same`() {
        assertEquals(check(DEFAULT_TERMINAL), TerminalLayouts.checkDocument(JSONObject(DEFAULT_TERMINAL), targets))
    }

    // The document

    @Test
    fun `text that is not one JSON value fails as such`() {
        assertOnly(Kind.InvalidJson, "", "{")
        assertOnly(Kind.InvalidJson, "", """${withTerminal()} {}""")
        assertOnly(Kind.InvalidJson, "", "[".repeat(MAX_JSON_DEPTH + 1))
    }

    @Test
    fun `the document names its format and has a portrait tree`() {
        assertOnly(Kind.WrongType, "", """[{"type":"terminal","id":"t"}]""")
        assertOnly(Kind.WrongType, "", "null")
        assertOnly(Kind.MissingField, "format", """{"portrait":{"type":"terminal","id":"t"}}""")
        assertOnly(Kind.WrongType, "format", """{"format":1,"portrait":{"type":"terminal","id":"t"}}""")
        assertOnly(Kind.UnknownFormat, "format", """{"format":"terminal-layout@2","portrait":{"type":"terminal","id":"t"}}""")
        assertOnly(Kind.MissingField, "portrait", """{"format":"terminal-layout@1","landscape":{"type":"terminal","id":"t"}}""")
        assertOnly(Kind.WrongType, "landscape", document("""{"type":"terminal","id":"t"}""", "null"))
        assertOnly(Kind.UnknownKey, "tablet", """{"format":"terminal-layout@1","portrait":{"type":"terminal","id":"t"},"tablet":{}}""")
    }

    @Test
    fun `values of the wrong type are named where they are`() {
        assertOnly(Kind.WrongType, "portrait.children[1]", withTerminal("\"toolbar\""))
        assertOnly(Kind.WrongType, "portrait.type", document("""{"type":7,"id":"t"}"""))
        assertOnly(Kind.WrongType, "portrait.id", document("""{"type":"terminal","id":7}"""))
        assertOnly(Kind.WrongType, "portrait.children", document("""{"type":"column","id":"c","children":{"type":"terminal","id":"t"}}"""))
        assertOnly(Kind.WrongType, "portrait.children[1].weight", withTerminal("""{"type":"spacer","id":"s","weight":"1"}"""))
        assertOnly(Kind.WrongType, "portrait.children[1].followKeyboard", withTerminal("""{"type":"keys","id":"k","followKeyboard":"yes"}"""))
        assertOnly(Kind.WrongType, "portrait.children[1].page", withTerminal("""{"type":"pluginPage","id":"p","page":["files"]}"""))
        assertOnly(
            Kind.WrongType,
            "portrait.children[1].children[0].label",
            withTerminal("""{"type":"tabs","id":"t","children":[{"type":"toolbar","id":"b","label":"Bar"}]}"""),
        )
        assertOnly(
            Kind.WrongType,
            "portrait.children[1].children[0].label.zh",
            withTerminal("""{"type":"tabs","id":"t","children":[{"type":"toolbar","id":"b","label":{"en":"Bar","zh":5}}]}"""),
        )
    }

    @Test
    fun `the format has no null values`() {
        assertOnly(Kind.WrongType, "portrait.id", document("""{"type":"terminal","id":null}"""))
        assertOnly(Kind.WrongType, "portrait.children[1].weight", withTerminal("""{"type":"spacer","id":"s","weight":null}"""))
        assertOnly(Kind.WrongType, "portrait.type", document("""{"type":null,"id":"t"}"""))
    }

    @Test
    fun `missing required keys are named`() {
        assertOnly(Kind.MissingField, "portrait.children[1].type", withTerminal("""{"id":"x"}"""))
        assertOnly(Kind.MissingField, "portrait.children[1].id", withTerminal("""{"type":"toolbar"}"""))
        assertOnly(Kind.MissingField, "portrait.children[1].children", withTerminal("""{"type":"row","id":"r"}"""))
        assertOnly(Kind.MissingField, "portrait.children[1].children", withTerminal("""{"type":"tabs","id":"t"}"""))
        assertOnly(Kind.MissingField, "portrait.children[1].page", withTerminal("""{"type":"pluginPage","id":"p"}"""))
    }

    @Test
    fun `keys the format does not have fail, style keys and stray labels among them`() {
        assertOnly(Kind.UnknownKey, "portrait.children[0].color", document("""{"type":"column","id":"c","children":[{"type":"terminal","id":"t","color":"red"}]}"""))
        assertOnly(Kind.UnknownKey, "portrait.padding", document("""{"type":"terminal","id":"t","padding":4}"""))
        assertOnly(Kind.UnknownKey, "portrait.children[1].label", withTerminal("""{"type":"toolbar","id":"b","label":{"en":"Bar"}}"""))
        assertOnly(Kind.UnknownKey, "portrait.children[1].followKeyboard", withTerminal("""{"type":"statusLines","id":"s","followKeyboard":true}"""))
        assertOnly(Kind.UnknownKey, "portrait.children[1].children", withTerminal("""{"type":"toolbar","id":"b","children":[]}"""))
        assertOnly(Kind.UnknownKey, "portrait.children[1].visibleWhen", withTerminal("""{"type":"toolbar","id":"b","visibleWhen":[]}"""))
    }

    @Test
    fun `node types the format does not have fail`() {
        assertOnly(Kind.UnknownNodeType, "portrait.children[1].type", withTerminal("""{"type":"split","id":"s","children":[]}"""))
        assertOnly(Kind.UnknownNodeType, "portrait.children[1].type", withTerminal("""{"type":"Toolbar","id":"b"}"""))
        assertOnly(Kind.UnknownNodeType, "portrait.children[1].type", withTerminal("""{"type":"assistantBar","id":"ai"}"""))
        assertOnly(Kind.UnknownNodeType, "portrait.children[1].type", withTerminal("""{"type":"webview","id":"w"}"""))
    }

    @Test
    fun `node ids are lowercase letters, digits, dashes and underscores`() {
        assertOnly(Kind.InvalidId, "portrait.id", document("""{"type":"terminal","id":"Term"}"""))
        assertOnly(Kind.InvalidId, "portrait.id", document("""{"type":"terminal","id":"my term"}"""))
        assertOnly(Kind.InvalidId, "portrait.id", document("""{"type":"terminal","id":""}"""))
        assertOnly(Kind.InvalidId, "portrait.id", document("""{"type":"terminal","id":"${"t".repeat(65)}"}"""))
        valid(document("""{"type":"terminal","id":"${"t".repeat(64)}"}"""))
        valid(document("""{"type":"terminal","id":"term_1-a"}"""))
    }

    @Test
    fun `weights are above 0 and at most 100`() {
        assertOnly(Kind.InvalidWeight, "portrait.children[1].weight", withTerminal("""{"type":"spacer","id":"s","weight":0}"""))
        assertOnly(Kind.InvalidWeight, "portrait.children[1].weight", withTerminal("""{"type":"spacer","id":"s","weight":-1}"""))
        assertOnly(Kind.InvalidWeight, "portrait.children[1].weight", withTerminal("""{"type":"spacer","id":"s","weight":100.5}"""))
    }

    @Test
    fun `tabs need a label the screen reader can read`() {
        fun tabs(child: String) = withTerminal("""{"type":"tabs","id":"t","children":[$child]}""")
        assertOnly(Kind.MissingLabel, "portrait.children[1].children[0].label", tabs("""{"type":"toolbar","id":"b"}"""))
        assertOnly(Kind.MissingLabel, "portrait.children[1].children[0].label.en", tabs("""{"type":"toolbar","id":"b","label":{"zh":"工具栏"}}"""))
        assertOnly(Kind.MissingLabel, "portrait.children[1].children[0].label.en", tabs("""{"type":"toolbar","id":"b","label":{"en":"  "}}"""))
        assertOnly(Kind.MissingLabel, "portrait.children[1].children[0].label.en", tabs("""{"type":"toolbar","id":"b","label":{}}"""))
    }

    @Test
    fun `plugin pages name only what the plugin declares`() {
        assertOnly(Kind.UnknownTarget, "portrait.children[1].page", withTerminal("""{"type":"pluginPage","id":"p","page":"elsewhere"}"""))
        assertOnly(Kind.UnknownTarget, "portrait.children[1].page", withTerminal("""{"type":"pluginPage","id":"p","page":""}"""))
    }

    @Test
    fun `several problems are all reported, in document order, up to the limit`() {
        assertEquals(
            listOf(
                TerminalLayoutProblem(Kind.UnknownNodeType, "portrait.children[1].type"),
                TerminalLayoutProblem(Kind.MissingField, "portrait.children[2].id"),
                TerminalLayoutProblem(Kind.InvalidWeight, "portrait.children[3].weight"),
            ),
            problems(withTerminal("""{"type":"menu","id":"m"}""", """{"type":"toolbar"}""", """{"type":"spacer","id":"s","weight":0}""")),
        )
        val keys = JSONObject().put("type", "terminal").put("id", "t")
        repeat(MAX_LAYOUT_PROBLEMS * 2) { keys.put("style$it", 1) }
        val reported = problems(document(keys.toString()))
        assertEquals(MAX_LAYOUT_PROBLEMS, reported.size)
        assertTrue(reported.all { it.kind == Kind.UnknownKey })
    }

    @Test
    fun `drawing rules run only on a document that reads cleanly`() {
        // No terminal either, but the unknown key is the problem to fix first.
        assertOnly(Kind.UnknownKey, "portrait.children[0].colour", document("""{"type":"column","id":"c","children":[{"type":"toolbar","id":"b","colour":"red"}]}"""))
    }

    @Test
    fun `drawing problems of a document read cleanly are reported with document paths`() {
        assertOnly(Kind.NoTerminal, "landscape", document("""{"type":"terminal","id":"t"}""", """{"type":"toolbar","id":"b"}"""))
        assertOnly(
            Kind.TerminalInTabs,
            "portrait.children[0]",
            document("""{"type":"tabs","id":"t","children":[{"type":"terminal","id":"term","label":{"en":"Shell"}}]}"""),
        )
    }

    companion object {
        /**
         * The app's default terminal page as of the P1-4 baseline, in the spec 6.1 nodes. Its
         * width-dependent parts (the tab strip on wide windows, the session button otherwise,
         * the tabs inside the top bar in short landscape) cannot be written in the format; the
         * tab strip and the toolbar would have to adapt by themselves (see the delivery notes).
         */
        val DEFAULT_TERMINAL = """
            {"format":"terminal-layout@1","portrait":{"type":"column","id":"root","children":[
              {"type":"toolbar","id":"bar"},
              {"type":"statusLines","id":"status"},
              {"type":"sessionTabs","id":"tabs"},
              {"type":"terminal","id":"term"},
              {"type":"keys","id":"keys","followKeyboard":true}
            ]}}
        """.trimIndent()
    }
}
