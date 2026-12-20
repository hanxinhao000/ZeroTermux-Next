package dev.zerotermux.terminal.data

import dev.zerotermux.terminal.TERMUX_PROPERTIES_HOME
import dev.zerotermux.terminal.TermuxBell
import dev.zerotermux.terminal.TermuxProperties
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

class TermuxPropertiesFileTest {
    private lateinit var root: File
    private lateinit var home: File
    private lateinit var prefix: File

    @Before
    fun setUp() {
        root = Files.createTempDirectory("termux-props").toFile()
        home = File(root, "home").apply { mkdirs() }
        prefix = File(root, "usr").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun write(relative: String, text: String) {
        File(home, relative).apply { parentFile.mkdirs() }.writeText(text)
    }

    @Test
    fun noFileGivesDefaultsAndNoSource() {
        val p = readTermuxProperties(home, prefix)
        assertEquals(TermuxProperties(), p)
        assertNull(p.sourcePath)
    }

    @Test
    fun primaryFileIsReadAndRecordsItsGuestPath() {
        write(".termux/termux.properties", "bell-character=beep\n")
        val p = readTermuxProperties(home, prefix)
        assertEquals(TermuxBell.Beep, p.bellCharacter)
        assertEquals("$TERMUX_PROPERTIES_HOME/.termux/termux.properties", p.sourcePath)
    }

    @Test
    fun secondaryFileIsUsedOnlyWithoutThePrimary() {
        write(".config/termux/termux.properties", "bell-character=ignore\n")
        assertEquals(TermuxBell.Ignore, readTermuxProperties(home, prefix).bellCharacter)
        write(".termux/termux.properties", "bell-character=beep\n")
        assertEquals(TermuxBell.Beep, readTermuxProperties(home, prefix).bellCharacter)
    }

    @Test
    fun theFileIsReadAgainOnEveryCall() {
        write(".termux/termux.properties", "fullscreen=false\n")
        assertFalse(readTermuxProperties(home, prefix).fullscreen)
        write(".termux/termux.properties", "fullscreen=true\n")
        assertTrue(readTermuxProperties(home, prefix).fullscreen)
    }

    @Test
    fun aSymlinkedPrimaryIsSkippedLikeOfficial() {
        write("real.properties", "bell-character=beep\n")
        write(".config/termux/termux.properties", "bell-character=ignore\n")
        val link = File(home, ".termux/termux.properties").apply { parentFile.mkdirs() }
        val made = runCatching { Files.createSymbolicLink(link.toPath(), File(home, "real.properties").toPath()) }
        assumeTrue(made.isSuccess)
        assertEquals(TermuxBell.Ignore, readTermuxProperties(home, prefix).bellCharacter)
    }

    @Test
    fun aDirectoryNamedLikeTheFileIsIgnored() {
        File(home, ".termux/termux.properties").mkdirs()
        assertEquals(TermuxProperties(), readTermuxProperties(home, prefix))
    }

    @Test
    fun aMalformedUnicodeEscapeReadsAsDefaults() {
        write(".termux/termux.properties", "fullscreen=true\nextra-keys=\\uZZZZ\n")
        assertEquals(TermuxProperties(), readTermuxProperties(home, prefix))
    }

    @Test
    fun defaultWorkingDirectoryIsCheckedOnTheHost() {
        File(home, "work").mkdirs()
        write(".termux/termux.properties", "default-working-directory=$TERMUX_PROPERTIES_HOME/work\n")
        assertEquals("$TERMUX_PROPERTIES_HOME/work", readTermuxProperties(home, prefix).defaultWorkingDirectory)
        write(".termux/termux.properties", "default-working-directory=$TERMUX_PROPERTIES_HOME/missing\n")
        assertEquals(TERMUX_PROPERTIES_HOME, readTermuxProperties(home, prefix).defaultWorkingDirectory)
        File(prefix, "tmp").mkdirs()
        assertTrue(guestDirectoryUsable("/data/data/com.termux/files/usr/tmp", home, prefix))
        assertFalse(guestDirectoryUsable("/data/data/com.termux/files/usr/nope", home, prefix))
    }
}
