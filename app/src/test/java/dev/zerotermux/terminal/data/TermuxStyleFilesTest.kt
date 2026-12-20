package dev.zerotermux.terminal.data

import dev.zerotermux.runtime.TermuxBell
import dev.zerotermux.runtime.TermuxProperties
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.terminal.TermuxColorsResult
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TermuxStyleFilesTest {
    private lateinit var filesDir: File
    private lateinit var home: File

    @Before
    fun setUp() {
        filesDir = Files.createTempDirectory("termux-style").toFile()
        home = File(filesDir, "environments/7/home").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        filesDir.deleteRecursively()
    }

    private fun write(relative: String, text: String) {
        File(home, relative).apply { parentFile.mkdirs() }.writeText(text)
    }

    @Test
    fun noFilesGiveAnEmptyStyle() {
        val style = readTermuxStyle(filesDir, 7)
        assertNull(style.colors)
        assertNull(style.colorsError)
        assertNull(style.fontPath)
        assertEquals(dev.zerotermux.terminal.TermuxProperties(), style.properties)
    }

    @Test
    fun colorsPropertiesAndFontAreReadTogetherFromDisk() {
        write(".termux/termux.properties", "bell-character=beep\n")
        write(".termux/colors.properties", "foreground=#abcdef\n")
        write(".termux/font.ttf", "not really a font")
        val style = readTermuxStyle(filesDir, 7)
        assertEquals(TermuxBell.Beep, style.properties.bellCharacter)
        assertEquals(0xFFABCDEF.toInt(), style.colors?.foreground)
        assertEquals(File(home, ".termux/font.ttf").absolutePath, style.fontPath)
    }

    @Test
    fun aRejectedColorsFileIsReportedByItsFirstBadKey() {
        write(".termux/colors.properties", "foreground=#ffffff\nbackground=nope\n")
        val style = readTermuxStyle(filesDir, 7)
        assertNull(style.colors)
        assertEquals("background", style.colorsError)
    }

    @Test
    fun anEmptyFontFileCountsAsNone() {
        write(".termux/font.ttf", "")
        assertNull(readTermuxStyle(filesDir, 7).fontPath)
        assertNull(termuxFontFile(home))
    }

    @Test
    fun colorsAreOnlyReadFromTheTermuxDirectory() {
        write(".config/termux/colors.properties", "foreground=#ffffff\n")
        assertNull(readTermuxColors(home))
        write(".termux/colors.properties", "")
        assertTrue(readTermuxColors(home) is TermuxColorsResult.Valid)
    }

    @Test
    fun aBrokenEscapeRejectsTheColorsFile() {
        write(".termux/colors.properties", "foreground=\\uZZ\n")
        assertTrue(readTermuxColors(home) is TermuxColorsResult.Invalid)
    }

    @Test
    fun everyReloadAdvancesTheRevision() {
        val before = TermuxStyleReloads.revision.value
        TermuxStyleReloads.reload()
        TermuxStyleReloads.reload()
        assertEquals(before + 2, TermuxStyleReloads.revision.value)
    }

    private fun env(id: Long, runtime: RuntimeKind, lastUsedAt: Long?) = LinuxEnvironment(
        id, Distribution.Other, runtime, 1L, EnvironmentStatus.Ready, lastUsedAt = lastUsedAt,
    )

    @Test
    fun theTargetIsTheTermuxEnvironmentUsedMostRecently() {
        val list = listOf(env(1, RuntimeKind.Termux, 100), env(2, RuntimeKind.PRoot, 900), env(3, RuntimeKind.Termux, 500))
        assertEquals(3L, reloadTargetEnvironment(list))
    }

    @Test
    fun withoutAnyUseTheFirstCreatedTermuxEnvironmentIsTheTarget() {
        val list = listOf(env(5, RuntimeKind.Termux, null), env(2, RuntimeKind.Termux, null), env(1, RuntimeKind.PRoot, 9))
        assertEquals(2L, reloadTargetEnvironment(list))
    }

    @Test
    fun withoutATermuxEnvironmentThereIsNoTarget() {
        assertNull(reloadTargetEnvironment(listOf(env(1, RuntimeKind.PRoot, 9))))
        assertNull(reloadTargetEnvironment(emptyList()))
    }
}
