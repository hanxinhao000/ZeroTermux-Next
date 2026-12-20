package dev.zerotermux.app

import dev.zerotermux.plugins.PluginTerminalColors
import dev.zerotermux.terminal.TermuxColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class TermuxStyleStateTest {
    private val base = PluginTerminalColors(
        foreground = 0xFF111111.toInt(),
        background = 0xFF222222.toInt(),
        cursor = 0xFF333333.toInt(),
        ansi = List(16) { 0xFF000000.toInt() + it },
    )

    @Test
    fun noFileLeavesTheSchemeAlone() {
        assertSame(base, base.withTermuxColors(null))
    }

    @Test
    fun onlyTheNamedColorsChange() {
        val out = base.withTermuxColors(TermuxColors(foreground = 0xFFAAAAAA.toInt(), palette = mapOf(3 to 0xFF123456.toInt())))
        assertEquals(0xFFAAAAAA.toInt(), out.foreground)
        assertEquals(base.background, out.background)
        assertEquals(base.cursor, out.cursor)
        assertEquals(0xFF123456.toInt(), out.ansi[3])
        assertEquals(base.ansi[4], out.ansi[4])
    }

    @Test
    fun paletteEntriesAboveFifteenDoNotTouchTheSixteenAnsiColors() {
        val out = base.withTermuxColors(TermuxColors(palette = mapOf(16 to 1, 255 to 2)))
        assertEquals(base.ansi, out.ansi)
    }

    @Test
    fun cursorAndBackgroundOverlay() {
        val out = base.withTermuxColors(TermuxColors(background = 5, cursor = 6))
        assertEquals(5, out.background)
        assertEquals(6, out.cursor)
    }
}
