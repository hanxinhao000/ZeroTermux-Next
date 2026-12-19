package dev.zerotermux.plugins.layout

import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.TerminalAction
import dev.zerotermux.plugins.TerminalGestureBinding
import dev.zerotermux.plugins.TerminalGesturesContribution
import dev.zerotermux.plugins.TerminalKeyBinding
import dev.zerotermux.plugins.TerminalKeyboardContribution
import dev.zerotermux.plugins.TerminalToolbarAdd
import dev.zerotermux.plugins.TerminalToolbarContribution
import dev.zerotermux.plugins.TerminalToolbarMove
import dev.zerotermux.terminal.TopBarItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalInteractionTest {
    private val keyboard = TerminalAction.HostCommand("toggle-keyboard")
    private val status = TerminalAction.SendText("git status\r")

    @Test
    fun `no changes keep every default`() {
        assertSame(TerminalInteraction.None, TerminalInteraction.compose(listOf(TerminalInteractionChanges("a.p"))))
        assertEquals(APP_TOOLBAR_IDS.map { ToolbarEntry.App(it) }, TerminalInteraction.None.toolbar(APP_TOOLBAR_IDS).entries)
        assertTrue(TerminalInteraction.None.showKeyboardOnOpen)
    }

    @Test
    fun `the app's toolbar ids are the top bar's`() {
        assertEquals(APP_TOOLBAR_IDS, TopBarItem.entries.map { it.toolbarId })
    }

    @Test
    fun `the outer plugin wins a gesture and null takes the default away`() {
        val composed = TerminalInteraction.compose(
            listOf(
                TerminalInteractionChanges(
                    "inner.p",
                    gestures = TerminalGesturesContribution(
                        listOf(TerminalGestureBinding("double-tap", status), TerminalGestureBinding("swipe-left", status)),
                        wordCharacters = "-",
                    ),
                ),
                TerminalInteractionChanges(
                    "outer.p",
                    gestures = TerminalGesturesContribution(
                        listOf(TerminalGestureBinding("double-tap", keyboard), TerminalGestureBinding("swipe-left", null)),
                    ),
                ),
            ),
        )
        assertEquals(TerminalBinding("outer.p", keyboard), composed.gestures["double-tap"])
        assertEquals(TerminalBinding("outer.p", null), composed.gestures["swipe-left"])
        assertEquals("-", composed.wordCharacters)
    }

    @Test
    fun `keys bind in one spelling and null restores the default`() {
        val composed = TerminalInteraction.compose(
            listOf(
                TerminalInteractionChanges(
                    "inner.p",
                    keyboard = TerminalKeyboardContribution(
                        showOnOpen = false,
                        keys = listOf(TerminalKeyBinding("alt+ctrl+k", status), TerminalKeyBinding("volume-up", keyboard)),
                    ),
                ),
                TerminalInteractionChanges(
                    "outer.p",
                    keyboard = TerminalKeyboardContribution(keys = listOf(TerminalKeyBinding("volume-up", null))),
                ),
            ),
        )
        assertEquals(TerminalBinding("inner.p", status), composed.keys["ctrl+alt+k"])
        assertNull(composed.keys["volume-up"])
        assertEquals(false, composed.showKeyboardOnOpen)
    }

    @Test
    fun `canonical keys order modifiers and refuse malformed names`() {
        assertEquals("ctrl+shift+f1", canonicalKey("shift+ctrl+f1"))
        assertEquals("enter", canonicalKey("enter"))
        assertNull(canonicalKey("ctrl+ctrl+a"))
        assertNull(canonicalKey("ctrl+"))
        assertNull(canonicalKey("ctrl"))
    }

    @Test
    fun `the toolbar removes, moves and adds in order and ignores what is absent`() {
        val sync = TerminalToolbarAdd("sync", LocalizedText(mapOf("en" to "Sync")), null, TerminalAction.RunAction("sync"), after = "ai")
        val composed = TerminalInteraction.compose(
            listOf(
                TerminalInteractionChanges(
                    "a.p",
                    toolbar = TerminalToolbarContribution(
                        remove = listOf("paste", "back", "nothing"),
                        move = listOf(TerminalToolbarMove("menu", after = null), TerminalToolbarMove("title", after = "gone")),
                        add = listOf(sync),
                    ),
                ),
            ),
        ).toolbar(APP_TOOLBAR_IDS)
        assertEquals(
            listOf(
                ToolbarEntry.App("menu"),
                ToolbarEntry.App("title"),
                ToolbarEntry.App("keyboard"),
                ToolbarEntry.App("sessions"),
                ToolbarEntry.App("ai"),
                ToolbarEntry.Plugin("a.p", "sync", sync.label, null, sync.action),
            ),
            composed.entries,
        )
        assertEquals(2, composed.ignored.size)
    }

    @Test
    fun `an add whose anchor is gone still shows at the end`() {
        val add = TerminalToolbarAdd("x", LocalizedText(mapOf("en" to "X")), null, keyboard, after = "missing")
        val composed = TerminalInteraction.compose(
            listOf(TerminalInteractionChanges("a.p", toolbar = TerminalToolbarContribution(add = listOf(add)))),
        ).toolbar(listOf("back"))
        assertEquals(listOf(ToolbarEntry.App("back"), ToolbarEntry.Plugin("a.p", "x", add.label, null, keyboard)), composed.entries)
    }

    @Test
    fun `each region applies in its own order`() {
        val a = TerminalInteractionChanges(
            "a.p",
            gestures = TerminalGesturesContribution(listOf(TerminalGestureBinding("tap", status))),
            keyboard = TerminalKeyboardContribution(keys = listOf(TerminalKeyBinding("f1", status))),
        )
        val b = TerminalInteractionChanges(
            "b.p",
            gestures = TerminalGesturesContribution(listOf(TerminalGestureBinding("tap", keyboard))),
            keyboard = TerminalKeyboardContribution(keys = listOf(TerminalKeyBinding("f1", keyboard))),
        )
        // b is outermost for gestures, a for keys.
        val composed = TerminalInteraction.compose(gestures = listOf(a, b), keyboard = listOf(b, a), toolbar = emptyList())
        assertEquals("b.p", composed.gestures.getValue("tap").pluginId)
        assertEquals("a.p", composed.keys.getValue("f1").pluginId)
    }
}
