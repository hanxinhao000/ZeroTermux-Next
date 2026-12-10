package dev.zerotermux.plugins.data

import dev.zerotermux.plugins.PluginTerminalColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TerminalColorsCodecTest {
    private val colors = PluginTerminalColors(
        foreground = 0xFFE4E4EA.toInt(),
        background = 0xFF091242.toInt(),
        cursor = null,
        ansi = (0 until 16).map { (0xFF000000 or (it * 0x101010).toLong()).toInt() },
    )

    @Test
    fun customColorsSurviveStoring() {
        assertEquals(colors, decodeTerminalColors(encodeTerminalColors(colors)))
    }

    @Test
    fun storedFormIsTextBackgroundThenTheSixteenColors() {
        val stored = encodeTerminalColors(colors).split(",")
        assertEquals(listOf("E4E4EA", "091242", "000000"), stored.take(3))
        assertEquals(18, stored.size)
    }

    @Test
    fun aValueThatIsNotEighteenColorsReadsAsNoCustomColors() {
        assertNull(decodeTerminalColors("E4E4EA,091242"))
        assertNull(decodeTerminalColors(encodeTerminalColors(colors).replaceFirst("E4E4EA", "nothex")))
    }
}
