package dev.zerotermux.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalLayoutNodeTest {
    @Test
    fun defaultLayoutReadsInThePageOrder() {
        // The screen reader moves through the page in this order; the layout tree must keep it.
        assertEquals(
            listOf(
                TerminalLayoutNode.TopBar::class,
                TerminalLayoutNode.PluginStatus::class,
                TerminalLayoutNode.SessionTabs::class,
                TerminalLayoutNode.TerminalView::class,
                TerminalLayoutNode.SessionState::class,
                TerminalLayoutNode.AgentBar::class,
                TerminalLayoutNode.ExtraKeys::class,
            ),
            DefaultTerminalLayout.leaves().map { it::class },
        )
    }

    @Test
    fun defaultTopBarKeepsItsItemOrder() {
        val bar = DefaultTerminalLayout.leaves().filterIsInstance<TerminalLayoutNode.TopBar>().single()
        assertEquals(
            listOf(
                TopBarItem.Back,
                TopBarItem.Title,
                TopBarItem.KeyboardToggle,
                TopBarItem.Sessions,
                TopBarItem.Ai,
                TopBarItem.Paste,
                TopBarItem.More,
            ),
            bar.items,
        )
    }

    @Test
    fun defaultLayoutShowsEverythingAndHasOneTerminal() {
        assertTrue(DefaultTerminalLayout.leaves().all { it.visible })
        assertEquals(1, DefaultTerminalLayout.leaves().count { it is TerminalLayoutNode.TerminalView })
    }

    @Test
    fun onlyTheTerminalAndWhatHoldsItFill() {
        assertTrue(TerminalLayoutNode.TerminalView().fills)
        assertTrue(DefaultTerminalLayout.fills)
        assertFalse(TerminalLayoutNode.TopBar(TopBarItem.entries).fills)
        assertFalse(TerminalLayoutNode.Column(listOf(TerminalLayoutNode.AgentBar(), TerminalLayoutNode.ExtraKeys())).fills)
        assertTrue(TerminalLayoutNode.Row(listOf(TerminalLayoutNode.AgentBar(), TerminalLayoutNode.TerminalView())).fills)
    }
}
