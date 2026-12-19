package dev.zerotermux.terminal

import dev.zerotermux.plugins.data.TerminalLayouts
import dev.zerotermux.plugins.layout.TerminalLayout
import dev.zerotermux.plugins.layout.TerminalLayoutCheck
import dev.zerotermux.plugins.layout.TerminalLayoutTargets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginLayoutTreeTest {
    private fun layout(json: String): TerminalLayout =
        (TerminalLayouts.check(json, TerminalLayoutTargets(setOf("dash"))) as TerminalLayoutCheck.Valid).layout

    @Test
    fun `a layout without the toolbar has no top bar and sits in a dock`() {
        val tree = layout("""{"format":"terminal-layout@1","portrait":{"type":"terminal","id":"t"}}""").toPageTree("a.p", landscape = false)
        val dock = tree as TerminalLayoutNode.KeyboardDock
        assertEquals(null, dock.keys)
        // The terminal brings its state bar and the AI's bar, which no layout can drop.
        assertEquals(
            listOf(TerminalLayoutNode.TerminalView::class, TerminalLayoutNode.SessionState::class, TerminalLayoutNode.AgentBar::class),
            tree.leaves().map { it::class },
        )
    }

    @Test
    fun `keys following the keyboard make their column the dock`() {
        val tree = layout(
            """{"format":"terminal-layout@1","portrait":{"type":"column","id":"root","children":[
              {"type":"terminal","id":"t"},{"type":"toolbar","id":"bar"},{"type":"keys","id":"k","followKeyboard":true}]}}""",
        ).toPageTree("a.p", landscape = false)
        val dock = tree as TerminalLayoutNode.KeyboardDock
        assertTrue(dock.keys != null)
        val leaves = tree.leaves().map { it::class }
        // The toolbar moved under the terminal, in reading order, and the keys come last.
        assertEquals(TerminalLayoutNode.TopBar::class, leaves[3])
        assertEquals(TerminalLayoutNode.ExtraKeys::class, leaves.last())
    }

    @Test
    fun `weights, pages and tabs carry over in landscape`() {
        val tree = layout(
            """{"format":"terminal-layout@1","portrait":{"type":"terminal","id":"t"},
              "landscape":{"type":"row","id":"root","children":[
                {"type":"terminal","id":"t","weight":3},
                {"type":"tabs","id":"side","children":[
                  {"type":"pluginPage","id":"p","page":"dash","label":{"en":"Dash"}},
                  {"type":"spacer","id":"s","weight":1,"label":{"en":"Empty"}}]}]}}""",
        ).toPageTree("a.p", landscape = true)
        val row = (tree as TerminalLayoutNode.KeyboardDock).content as TerminalLayoutNode.Row
        assertEquals(3f, row.children[0].weight)
        val tabs = row.children[1] as TerminalLayoutNode.Tabs
        assertEquals("side", tabs.id)
        assertEquals(TerminalLayoutNode.PluginPage("a.p", "dash", weight = 1f), tabs.tabs[0].node)
    }
}
