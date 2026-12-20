package dev.zerotermux.terminal

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TermuxViewColorsTest {

    @Test
    fun parsesTheOfficialColorForms() {
        assertEquals(0xFFFFFFFF.toInt(), TermuxViewColors.parse("#fff"))
        assertEquals(0xFF112233.toInt(), TermuxViewColors.parse("#112233"))
        assertEquals(0xFF123456.toInt(), TermuxViewColors.parse("#123456"))
        // Four digits a component scale down to eight bits, truncating like the official parser.
        assertEquals(0xFF336699.toInt(), TermuxViewColors.parse("#333366669999"))
        assertEquals(0xFFFF0000.toInt(), TermuxViewColors.parse("rgb:f/0/0"))
        assertEquals(0xFF80FF00.toInt(), TermuxViewColors.parse("rgb:80/ff/00"))
    }

    @Test
    fun rejectsMalformedColors() {
        assertNull(TermuxViewColors.parse(""))
        assertNull(TermuxViewColors.parse("red"))
        assertNull(TermuxViewColors.parse("#"))
        assertNull(TermuxViewColors.parse("#12"))
        assertNull(TermuxViewColors.parse("#12345"))
        assertNull(TermuxViewColors.parse("#gggggg"))
        assertNull(TermuxViewColors.parse("#-1-1-1"))
        assertNull(TermuxViewColors.parse("rgb:ff/ff"))
        assertNull(TermuxViewColors.parse("#1111122222333334444"))
    }

    @Test
    fun readsCursorAndHighPaletteEntriesOnly() {
        val style = TermuxViewColors.fromProperties(
            mapOf(
                "cursor" to "#ff0000",
                "color15" to "#111111",
                "color16" to "#010203",
                "color255" to "#fefefe",
                "color256" to "#222222",
                "color17" to "nonsense",
                "colorx" to "#333333",
                "foreground" to "#444444",
            ),
        )
        assertEquals(0xFFFF0000.toInt(), style.cursorColor)
        assertEquals(mapOf(16 to 0xFF010203.toInt(), 255 to 0xFFFEFEFE.toInt()), style.palette)
    }

    @Test
    fun noEntriesMeansNoStyle() {
        val style = TermuxViewColors.fromProperties(emptyMap())
        assertNull(style.cursorColor)
        assertEquals(emptyMap<Int, Int>(), style.palette)
    }

    @Test
    fun xtermBaseIsTheCubeAndTheGrayRamp() {
        assertEquals(0xFF000000.toInt(), TermuxViewColors.xtermColor(16))
        assertEquals(0xFF0000FF.toInt(), TermuxViewColors.xtermColor(21))
        assertEquals(0xFF5FD787.toInt(), TermuxViewColors.xtermColor(16 + 36 + 6 * 4 + 2))
        assertEquals(0xFFFFFFFF.toInt(), TermuxViewColors.xtermColor(231))
        assertEquals(0xFF080808.toInt(), TermuxViewColors.xtermColor(232))
        assertEquals(0xFFEEEEEE.toInt(), TermuxViewColors.xtermColor(255))
    }

    @Test
    fun paletteStaysSixteenWithoutOverrides() {
        val ansi = List(16) { 0xFF000000.toInt() or it }
        assertArrayEquals(ansi.toIntArray(), TermuxViewColors.palette(ansi, null))
        assertArrayEquals(ansi.toIntArray(), TermuxViewColors.palette(ansi, TermuxViewStyle(cursorColor = 1)))
    }

    @Test
    fun paletteHasAllEntriesWithOverridesOverXterm() {
        val ansi = List(16) { 0xFF000000.toInt() or it }
        val palette = TermuxViewColors.palette(ansi, TermuxViewStyle(palette = mapOf(100 to 0xFF123456.toInt())))
        assertEquals(256, palette.size)
        assertEquals(ansi, palette.take(16))
        assertEquals(0xFF123456.toInt(), palette[100])
        assertEquals(TermuxViewColors.xtermColor(99), palette[99])
        assertEquals(TermuxViewColors.xtermColor(255), palette[255])
    }
}
