package dev.zerotermux.terminal

import dev.zerotermux.runtime.TermuxProperties
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class TermuxViewColorsTest {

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
    fun theSessionViewTakesTheCursorAndOnlyTheHighPaletteEntries() {
        val style = TermuxStyle(
            colors = TermuxColors(
                foreground = 0xFF111111.toInt(),
                cursor = 0xFFFF0000.toInt(),
                palette = mapOf(1 to 0xFF010101.toInt(), 16 to 0xFF020202.toInt(), 255 to 0xFF030303.toInt()),
            ),
            fontPath = "/x/font.ttf",
            properties = TermuxProperties(fullscreen = true),
        )
        val view = style.toSessionView(fontStamp = 7L)
        assertEquals(true, view.properties.fullscreen)
        assertEquals(0xFFFF0000.toInt(), view.style.cursorColor)
        assertEquals(mapOf(16 to 0xFF020202.toInt(), 255 to 0xFF030303.toInt()), view.style.palette)
        assertEquals("/x/font.ttf", view.style.fontFile?.path?.replace('\\', '/'))
        assertEquals(7L, view.style.fontStamp)
    }

    @Test
    fun noColorsFileMeansNoCursorAndNoPalette() {
        val view = TermuxStyle().toSessionView()
        assertEquals(null, view.style.cursorColor)
        assertEquals(emptyMap<Int, Int>(), view.style.palette)
        assertEquals(null, view.style.fontFile)
    }

    @Test
    fun otherEnvironmentsKeepTheSixteenAnsiColors() {
        val ansi = List(16) { 0xFF000000.toInt() or it }
        assertArrayEquals(ansi.toIntArray(), TermuxViewColors.palette(ansi, null))
    }

    @Test
    fun aTermuxSessionWithoutOverridesGetsXtermBackSoADroppedColorIsRestored() {
        val ansi = List(16) { 0xFF000000.toInt() or it }
        val palette = TermuxViewColors.palette(ansi, TermuxViewStyle(cursorColor = 1))
        assertEquals(256, palette.size)
        assertEquals(TermuxViewColors.xtermColor(100), palette[100])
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
