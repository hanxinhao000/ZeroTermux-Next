package dev.zerotermux.terminal.data

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TermuxViewStyleFileTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun termux(name: String, text: String): File =
        File(folder.root, ".termux").also { it.mkdirs() }.let { File(it, name).apply { writeText(text) } }

    @Test
    fun noFilesIsNoStyle() {
        val style = readTermuxViewStyle(folder.root)
        assertNull(style.cursorColor)
        assertNull(style.fontFile)
        assertEquals(emptyMap<Int, Int>(), style.palette)
    }

    @Test
    fun readsCursorPaletteAndFont() {
        termux("colors.properties", "cursor=#00ff00\ncolor20=#010101\nforeground=#ffffff\n")
        termux("font.ttf", "not really a font but not empty")
        val style = readTermuxViewStyle(folder.root)
        assertEquals(0xFF00FF00.toInt(), style.cursorColor)
        assertEquals(mapOf(20 to 0xFF010101.toInt()), style.palette)
        assertNotNull(style.fontFile)
    }

    @Test
    fun emptyFontFileIsIgnored() {
        termux("font.ttf", "")
        assertNull(readTermuxViewStyle(folder.root).fontFile)
    }

    @Test
    fun malformedEscapeAddsNothing() {
        termux("colors.properties", "cursor=\\u12\n")
        assertNull(readTermuxViewStyle(folder.root).cursorColor)
    }

    @Test
    fun aDirectoryNamedLikeTheColorsFileIsNotRead() {
        File(folder.root, ".termux/colors.properties").mkdirs()
        assertNull(readTermuxViewStyle(folder.root).cursorColor)
    }
}
