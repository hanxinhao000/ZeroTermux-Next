package dev.zerotermux.terminal.data

import dev.zerotermux.terminal.DEFAULT_EXTRA_KEYS
import dev.zerotermux.terminal.TermuxExtraKeysStyle
import dev.zerotermux.terminal.TermuxProperties
import org.json.JSONException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TermuxExtraKeysParserTest {
    private fun parse(json: String, style: TermuxExtraKeysStyle = TermuxExtraKeysStyle.Default) =
        parseTermuxExtraKeys(json, style)

    @Test
    fun `the default layout has Termux's two rows with its symbols and the dash popup`() {
        val rows = parse(DEFAULT_EXTRA_KEYS)
        assertEquals(2, rows.size)
        assertEquals(listOf("ESC", "/", "-", "HOME", "UP", "END", "PGUP"), rows[0].map { it.key })
        assertEquals(listOf("TAB", "CTRL", "ALT", "LEFT", "DOWN", "RIGHT", "PGDN"), rows[1].map { it.key })
        // The default style shows arrows and well-known symbols, not HOME or END.
        assertEquals(listOf("ESC", "/", "―", "HOME", "↑", "END", "PGUP"), rows[0].map { it.display })
        assertEquals(listOf("↹", "CTRL", "ALT", "←", "↓", "→", "PGDN"), rows[1].map { it.display })
        val dash = rows[0][2]
        assertEquals("|", dash.popup?.key)
        assertEquals("|", dash.popup?.display)
        assertNull(rows[0][0].popup)
    }

    @Test
    fun `a bare string and an object with only key are the same key`() {
        val rows = parse("[['ESC', {key: 'ESC'}]]")
        assertEquals(rows[0][0], rows[0][1])
    }

    @Test
    fun `aliases resolve to the key name and take its display`() {
        val keys = parse("[['RETURN', 'CONTROL', 'PAGE UP']]")[0]
        assertEquals(listOf("ENTER", "CTRL", "PGUP"), keys.map { it.key })
        // The default style has a symbol for ENTER only; the others show their resolved names.
        assertEquals(listOf("↲", "CTRL", "PGUP"), keys.map { it.display })
    }

    @Test
    fun `a macro keeps its keys in order and its display joins them`() {
        val macro = parse("[[{macro: 'CTRL c'}]]")[0][0]
        assertTrue(macro.macro)
        assertEquals(listOf("CTRL", "c"), macro.keys)
        assertEquals("CTRL c", macro.key)
        assertEquals("CTRL c", macro.display)
    }

    @Test
    fun `a macro with trailing spaces names only its keys`() {
        val macro = parse("[[{macro: 'a b  '}]]")[0][0]
        assertEquals(listOf("a", "b"), macro.keys)
    }

    @Test
    fun `a display in the file replaces the style's symbol`() {
        val key = parse("[[{key: 'TAB', display: 'Tab'}]]")[0][0]
        assertEquals("Tab", key.display)
        assertEquals("TAB", key.key)
    }

    @Test
    fun `a popup is a key of its own and carries no popup`() {
        val key = parse("[[{key: 'a', popup: {macro: 'b c', popup: 'd'}}]]")[0][0]
        val popup = key.popup!!
        assertTrue(popup.macro)
        assertEquals(listOf("b", "c"), popup.keys)
        assertNull(popup.popup)
    }

    @Test
    fun `a popup given as a bare string is a single key`() {
        val popup = parse("[[{key: '-', popup: '|'}]]")[0][0].popup!!
        assertEquals(listOf("|"), popup.keys)
        assertFalse(popup.macro)
    }

    @Test
    fun `an object with both key and macro is refused`() {
        assertThrows(JSONException::class.java) { parse("[[{key: 'a', macro: 'b'}]]") }
    }

    @Test
    fun `an object with neither key nor macro is refused`() {
        assertThrows(JSONException::class.java) { parse("[[{display: 'x'}]]") }
    }

    @Test
    fun `a row that is not an array is refused`() {
        assertThrows(JSONException::class.java) { parse("[ 'ESC' ]") }
    }

    @Test
    fun `an element that is neither a string nor an object is refused`() {
        assertThrows(JSONException::class.java) { parse("[[1]]") }
    }

    @Test
    fun `a value that is not an array is refused`() {
        assertThrows(JSONException::class.java) { parse("{}") }
    }

    @Test
    fun `an empty matrix is an empty bar`() {
        assertEquals(emptyList<List<Any>>(), parse("[]"))
        assertEquals(listOf(emptyList<Any>()), parse("[[]]"))
    }

    @Test
    fun `arrows-only shows arrows and the dash but keeps words`() {
        val rows = parse(DEFAULT_EXTRA_KEYS, TermuxExtraKeysStyle.ArrowsOnly)
        assertEquals(listOf("ESC", "/", "―", "HOME", "↑", "END", "PGUP"), rows[0].map { it.display })
        assertEquals("TAB", rows[1][0].display)
    }

    @Test
    fun `all adds the less common symbols and the ISO control symbols`() {
        val rows = parse("[['ESC','CTRL','ALT','HOME','PGUP','KEYBOARD','DRAWER']]", TermuxExtraKeysStyle.All)
        assertEquals(listOf("⎋", "⎈", "⎇", "⇱", "⇑", "⌨", "☰"), rows[0].map { it.display })
    }

    @Test
    fun `arrows-all adds the less common symbols without the ISO control symbols`() {
        val rows = parse("[['ESC','CTRL','HOME','END']]", TermuxExtraKeysStyle.ArrowsAll)
        assertEquals(listOf("ESC", "CTRL", "⇱", "⇲"), rows[0].map { it.display })
    }

    @Test
    fun `none shows every key by its name`() {
        val rows = parse(DEFAULT_EXTRA_KEYS, TermuxExtraKeysStyle.None)
        assertEquals(listOf("-", "UP", "TAB"), listOf(rows[0][2].display, rows[0][4].display, rows[1][0].display))
    }

    @Test
    fun `an unknown style falls back to the default style`() {
        assertEquals(TermuxExtraKeysStyle.Default, TermuxExtraKeysStyle.parse("bogus"))
        assertEquals(TermuxExtraKeysStyle.Default, TermuxExtraKeysStyle.parse(null))
        assertEquals(TermuxExtraKeysStyle.All, TermuxExtraKeysStyle.parse("all"))
    }

    @Test
    fun `a key name the style does not know shows its name`() {
        val key = parse("[['F1']]")[0][0]
        assertEquals("F1", key.display)
    }

    @Test
    fun `rows come from the file only when it wrote extra-keys`() {
        val unwritten = TermuxProperties()
        assertEquals(null, termuxExtraKeyRows(unwritten))
        val written = unwritten.copy(extraKeys = "[['ESC','TAB']]", explicitKeys = setOf("extra-keys"))
        assertEquals(listOf(listOf("ESC", "TAB")), termuxExtraKeyRows(written)!!.map { row -> row.map { it.key } })
    }

    @Test
    fun `a value Termux refuses leaves the app's own rows`() {
        val broken = TermuxProperties(extraKeys = "[['ESC'", explicitKeys = setOf("extra-keys"))
        assertEquals(null, termuxExtraKeyRows(broken))
    }
}
