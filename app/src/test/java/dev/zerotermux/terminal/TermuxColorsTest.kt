package dev.zerotermux.terminal

import java.io.StringReader
import java.util.Properties
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TermuxColorsTest {

    private fun parse(text: String): TermuxColorsResult =
        parseTermuxColors(Properties().apply { load(StringReader(text)) })

    private fun valid(text: String): TermuxColors = (parse(text) as TermuxColorsResult.Valid).colors

    @Test
    fun colorSyntaxesFollowTheOfficialParser() {
        assertEquals(0xFFFF0000.toInt(), parseTermuxColor("#f00"))
        assertEquals(0xFF123456.toInt(), parseTermuxColor("#123456"))
        // Three-digit components scale 0xfff to 255.
        assertEquals(0xFFFFFFFF.toInt(), parseTermuxColor("#ffffffffffff"))
        assertEquals(0xFF000000.toInt(), parseTermuxColor("#000000000"))
        assertEquals(0xFFFF8800.toInt(), parseTermuxColor("rgb:f/8/0"))
        assertEquals(0xFFFF0000.toInt(), parseTermuxColor("rgb:ff/00/00"))
        assertEquals(0xFF00FF00.toInt(), parseTermuxColor("rgb:0000/ffff/0000"))
    }

    @Test
    fun malformedColorsAreNull() {
        assertNull(parseTermuxColor(""))
        assertNull(parseTermuxColor("#"))
        assertNull(parseTermuxColor("#12"))
        assertNull(parseTermuxColor("#1234"))
        assertNull(parseTermuxColor("red"))
        assertNull(parseTermuxColor("#gggggg"))
        assertNull(parseTermuxColor("rgb:ff/00"))
        assertNull(parseTermuxColor("rgb:"))
        assertNull(parseTermuxColor("123456"))
    }

    @Test
    fun theThreeBaseColorsAndThePaletteAreRead() {
        val c = valid("foreground=#ffffff\nbackground=#000000\ncursor=#ff0000\ncolor0=#111111\ncolor15=#eeeeee\ncolor200=#abcdef")
        assertEquals(0xFFFFFFFF.toInt(), c.foreground)
        assertEquals(0xFF000000.toInt(), c.background)
        assertEquals(0xFFFF0000.toInt(), c.cursor)
        assertEquals(setOf(0, 15, 200), c.palette.keys)
        assertEquals(0xFFABCDEF.toInt(), c.palette[200])
    }

    @Test
    fun colorIndexBoundsFollowTheOfficialArray() {
        assertEquals(0xFF010203.toInt(), valid("color255=#010203").palette[255])
        assertEquals(0xFF010203.toInt(), valid("color256=#010203").foreground)
        assertEquals(0xFF010203.toInt(), valid("color257=#010203").background)
        assertTrue(valid("color258=#010203").palette.isEmpty())
        assertEquals(TermuxColorsResult.Invalid("color259"), parse("color259=#010203"))
        assertEquals(TermuxColorsResult.Invalid("color-1"), parse("color-1=#010203"))
        assertEquals(TermuxColorsResult.Invalid("colorx"), parse("colorx=#010203"))
    }

    @Test
    fun anyBadPropertyRejectsTheWholeFile() {
        assertEquals(TermuxColorsResult.Invalid("color1"), parse("color0=#000000\ncolor1=oops"))
        assertEquals(TermuxColorsResult.Invalid("unknown"), parse("foreground=#ffffff\nunknown=#ffffff"))
        assertEquals(TermuxColorsResult.Invalid("foreground"), parse("foreground="))
    }

    @Test
    fun anEmptyFileSetsNothing() {
        assertEquals(TermuxColors(), valid(""))
    }

    @Test
    fun cursorIsDerivedFromABackgroundThatTheFileSets() {
        assertEquals(-1, valid("background=#000000").cursor)
        assertEquals(-1, valid("background=#222222").cursor)
        assertEquals(0xFF000000.toInt(), valid("background=#ffffff").cursor)
        assertEquals(0xFF000000.toInt(), valid("background=#888888").cursor)
        // An explicit cursor wins, and no background means the settings' cursor stays.
        assertEquals(0xFF00FF00.toInt(), valid("background=#000000\ncursor=#00ff00").cursor)
        assertNull(valid("foreground=#ffffff").cursor)
    }
}
