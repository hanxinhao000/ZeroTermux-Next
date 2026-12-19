package dev.zerotermux.terminal.data

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.zerotermux.terminal.TerminalRendering
import org.connectbot.terminal.TerminalCursorShape
import org.connectbot.terminal.TerminalDecorationRule
import org.connectbot.terminal.TerminalDecorations
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The debug-only rendering test entry: what a file turns into, and every way it is refused. */
class TerminalRenderingFileTest {

    @Test
    fun `an empty object keeps the terminal as it always looked`() {
        val rendering = TerminalRenderingFile.parse("{}")
        assertEquals(TerminalRendering(), rendering)
        assertSame(TerminalDecorations.None, rendering.decorations)
    }

    @Test
    fun `a full file sets every parameter and rule`() {
        val rendering = TerminalRenderingFile.parse(
            """
            {"cursorShape": "bar", "padding": 12, "scrollbar": true, "rules": [
              {"id": "url", "match": "pattern", "pattern": "https?://\\S+", "style": "link"},
              {"id": "err", "match": "pattern", "pattern": "(?i)\\berror\\b", "style": "highlight",
               "foreground": "#FF5555", "background": "#80000000", "bold": true},
              {"id": "osc", "match": "osc8-link", "style": "underline", "foreground": "#8BE9FD"},
              {"id": "prompt", "match": "prompt", "style": "marker", "color": "#50FA7B"}
            ]}
            """,
        )
        assertEquals(TerminalCursorShape.Bar, rendering.cursorShape)
        assertEquals(12.dp, rendering.padding)
        assertTrue(rendering.scrollbar)
        val rules = rendering.decorations.rules
        assertEquals(listOf("url", "err", "osc", "prompt"), rules.map { it.id })

        val url = rules[0] as TerminalDecorationRule.Pattern
        assertTrue(url.clickable)
        assertTrue(url.style.underline)
        assertEquals(Color.Unspecified, url.style.foreground)

        val err = rules[1] as TerminalDecorationRule.Pattern
        assertFalse(err.clickable)
        assertEquals(Color(0xFFFF5555), err.style.foreground)
        assertEquals(Color(0x80000000), err.style.background)
        assertTrue(err.style.bold)
        assertEquals(4 until 9, err.matcher.find("an  ERROR!", 0))

        val osc = rules[2] as TerminalDecorationRule.Osc8Links
        assertFalse(osc.clickable)
        assertTrue(osc.style.underline)
        assertEquals(Color(0xFF8BE9FD), osc.style.foreground)

        assertEquals(Color(0xFF50FA7B), (rules[3] as TerminalDecorationRule.PromptMarks).color)
    }

    @Test
    fun `a highlight without colors gets the host's highlight`() {
        val rule = TerminalRenderingFile.parse(
            """{"rules": [{"id": "w", "match": "pattern", "pattern": "warn", "style": "highlight"}]}""",
        ).decorations.rules.single() as TerminalDecorationRule.Pattern
        assertTrue(rule.style.background != Color.Unspecified)
        assertNull(rule.style.foreground.takeIf { it != Color.Unspecified })
    }

    @Test
    fun `files that cannot be applied are refused with the reason`() {
        val refused = mapOf(
            "not json" to "not a JSON object",
            """{"cursor": "bar"}""" to "unknown keys",
            """{"cursorShape": "beam"}""" to "cursorShape beam",
            """{"padding": 40}""" to "outside",
            """{"padding": "4"}""" to "whole number",
            """{"scrollbar": "yes"}""" to "true or false",
            """{"rules": {}}""" to "must be a list",
            """{"rules": [1]}""" to "not an object",
            """{"rules": [{"id": "a", "match": "pattern", "pattern": "(a)\\1", "style": "link"}]}""" to "backreferences",
            """{"rules": [{"id": "a", "match": "pattern", "style": "link"}]}""" to "pattern must be text",
            """{"rules": [{"id": "a", "match": "regex", "pattern": "a", "style": "link"}]}""" to "match regex",
            """{"rules": [{"id": "a", "match": "pattern", "pattern": "a", "style": "glow"}]}""" to "style glow",
            """{"rules": [{"id": "a", "match": "pattern", "pattern": "a", "style": "marker"}]}""" to "prompt rules",
            """{"rules": [{"id": "a", "match": "prompt", "style": "link"}]}""" to "marker style",
            """{"rules": [{"id": "a", "match": "osc8-link", "pattern": "a", "style": "link"}]}""" to "only pattern rules",
            """{"rules": [{"id": "a", "match": "pattern", "pattern": "a", "style": "link", "color": "#FFFFFF"}]}""" to "only prompt rules",
            """{"rules": [{"id": "a", "match": "pattern", "pattern": "a", "style": "link", "foreground": "red"}]}""" to "#RRGGBB",
            """{"rules": [{"id": "a", "match": "pattern", "pattern": "a", "style": "link", "action": {}}]}""" to "unknown keys",
            """{"rules": [{"id": "a", "match": "pattern", "pattern": "a", "style": "link"},
                         {"id": "a", "match": "pattern", "pattern": "b", "style": "link"}]}""" to "appears twice",
        )
        refused.forEach { (json, reason) ->
            val error = assertThrows(json, TerminalRenderingFile.Invalid::class.java) { TerminalRenderingFile.parse(json) }
            assertTrue("$json: ${error.message}", error.message.orEmpty().contains(reason))
        }
    }

    @Test
    fun `more rules than termlib applies are refused`() {
        val rules = (0..TerminalDecorations.MAX_RULES).joinToString(",") {
            """{"id": "r$it", "match": "pattern", "pattern": "a", "style": "underline"}"""
        }
        assertThrows(TerminalRenderingFile.Invalid::class.java) { TerminalRenderingFile.parse("""{"rules": [$rules]}""") }
    }
}
