package dev.zerotermux.terminal.data

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.defaultProfileId
import dev.zerotermux.plugins.PluginTerminalColors
import dev.zerotermux.terminal.ExtraKeyRows
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TermuxConfigTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val termuxDir: File get() = File(temporaryFolder.root, ".termux")

    private fun writeConfig(vararg files: Pair<String, String>) {
        termuxDir.mkdirs()
        files.forEach { (name, content) -> File(termuxDir, name).writeText(content) }
    }

    private fun currentColors() = PluginTerminalColors(
        foreground = 0xFFE4E4EA.toInt(),
        background = 0xFF1B1B22.toInt(),
        cursor = null,
        ansi = (0 until 16).map { 0xFF000000.toInt() or (it * 0x111111) },
    )

    private fun loaded(result: TermuxConfigResult): TermuxConfig =
        (result as TermuxConfigResult.Loaded).config

    @Test
    fun `termux default extra keys read as the app's built-in rows`() {
        writeConfig(
            "termux.properties" to """
                extra-keys = [['ESC','/','-','HOME','UP','END','PGUP'],['TAB','CTRL','ALT','LEFT','DOWN','RIGHT','PGDN']]
            """.trimIndent(),
        )
        val config = loaded(readTermuxConfig(termuxDir, currentColors()))
        assertEquals(ExtraKeyRows, config.keyRows)
        assertTrue(config.unsupported.isEmpty())
        assertTrue(config.errors.isEmpty())
    }

    @Test
    fun `key aliases and display arrows map to app labels`() {
        writeConfig(
            "termux.properties" to """
                extra-keys = [["ESCAPE","BACKSPACE","DELETE","RETURN","PAGEUP","PAGEDOWN","CTRL","ALT","F1"," "]]
            """.trimIndent(),
        )
        val config = loaded(readTermuxConfig(termuxDir, currentColors()))
        assertEquals(
            listOf(listOf("ESC", "BKSP", "DEL", "ENTER", "PGUP", "PGDN", "CTRL", "ALT", "F1", "SPACE")),
            config.keyRows,
        )
    }

    @Test
    fun `popup keeps its key and is listed as unsupported`() {
        writeConfig(
            "termux.properties" to """
                extra-keys = [[{"key":"ESC","popup":["1","2"]},"TAB"]]
            """.trimIndent(),
        )
        val config = loaded(readTermuxConfig(termuxDir, currentColors()))
        assertEquals(listOf(listOf("ESC", "TAB")), config.keyRows)
        assertEquals(listOf(TermuxConfigUnsupported("termux.properties", "popup")), config.unsupported)
    }

    @Test
    fun `macro display and app-level keys are unsupported`() {
        writeConfig(
            "termux.properties" to """
                extra-keys = [[{"macro":"ls -la"},{"key":"X","display":"Y"},"KEYBOARD","DRAWER","PASTE","SCROLL","SHIFT","FN"]]
            """.trimIndent(),
        )
        val config = loaded(readTermuxConfig(termuxDir, currentColors()))
        // Only the plain "X" key survives; every feature without an app equivalent is reported.
        assertEquals(listOf(listOf("X")), config.keyRows)
        assertEquals(
            setOf("macro", "display", "KEYBOARD", "DRAWER", "PASTE", "SCROLL", "SHIFT", "FN"),
            config.unsupported.map { it.name }.toSet(),
        )
        assertTrue(config.unsupported.all { it.file == "termux.properties" })
    }

    @Test
    fun `colors fill gaps from the current scheme and report cursor`() {
        writeConfig(
            "colors.properties" to """
                background=#204060
                color1=rgb:ff/00/00
                cursor=#FFFFFF
            """.trimIndent(),
        )
        val current = currentColors()
        val config = loaded(readTermuxConfig(termuxDir, current))
        val colors = config.colors!!
        assertEquals(0xFF204060.toInt(), colors.background)
        assertEquals(0xFFFF0000.toInt(), colors.ansi[1])
        assertEquals(current.foreground, colors.foreground)
        assertEquals(current.ansi[0], colors.ansi[0])
        assertEquals(current.ansi[15], colors.ansi[15])
        assertEquals(listOf(TermuxConfigUnsupported("colors.properties", "cursor")), config.unsupported)
    }

    @Test
    fun `ansi colors past fifteen are unsupported, past two hundred fifty-five are errors`() {
        writeConfig(
            "colors.properties" to """
                color15=#010203
                color16=#040506
                color255=#070809
            """.trimIndent(),
        )
        val config = loaded(readTermuxConfig(termuxDir, currentColors()))
        assertEquals(0xFF010203.toInt(), config.colors!!.ansi[15])
        assertEquals(
            setOf("color16", "color255"),
            config.unsupported.map { it.name }.toSet(),
        )
        assertTrue(config.errors.isEmpty())

        // An index past Termux's 256-entry palette is a format error and rejects the file.
        writeConfig(
            "colors.properties" to """
                color15=#010203
                color256=#0A0B0C
            """.trimIndent(),
        )
        val rejected = loaded(readTermuxConfig(termuxDir, currentColors()))
        assertNull(rejected.colors)
        assertEquals(listOf(TermuxConfigError("colors.properties", 2)), rejected.errors)
    }

    @Test
    fun `malformed extra keys reject only that file`() {
        writeConfig(
            "termux.properties" to """
                keyboard-height = 30%
                extra-keys = [["ESC",
            """.trimIndent(),
            "colors.properties" to "background=#112233",
        )
        val config = loaded(readTermuxConfig(termuxDir, currentColors()))
        assertNull(config.keyRows)
        assertEquals(0xFF112233.toInt(), config.colors!!.background)
        assertEquals(listOf(TermuxConfigError("termux.properties", 2)), config.errors)
    }

    @Test
    fun `a key object without exactly one of key or macro is a format error`() {
        writeConfig(
            "termux.properties" to """extra-keys = [[{"key":"ESC","macro":"ls"}]]""",
        )
        val config = loaded(readTermuxConfig(termuxDir, currentColors()))
        assertNull(config.keyRows)
        assertEquals(listOf(TermuxConfigError("termux.properties", 1)), config.errors)
    }

    @Test
    fun `missing directory and missing files are no config`() {
        assertEquals(TermuxConfigResult.NoConfig, readTermuxConfig(termuxDir, currentColors()))
        termuxDir.mkdirs()
        assertEquals(TermuxConfigResult.NoConfig, readTermuxConfig(termuxDir, currentColors()))
        assertFalse(hasTermuxConfig(termuxDir))
        writeConfig("colors.properties" to "background=#112233")
        assertTrue(hasTermuxConfig(termuxDir))
        assertTrue(readTermuxConfig(termuxDir, currentColors()) is TermuxConfigResult.Loaded)
    }

    @Test
    fun `a termux properties file with only comments has nothing to load`() {
        termuxDir.mkdirs()
        // The shape of the file Termux's bootstrap ships: every setting commented out.
        writeConfig("termux.properties" to "# extra-keys = [['ESC','TAB']]\n# bell-character = vibrate\n")
        assertFalse(hasTermuxConfig(termuxDir))
        writeConfig("termux.properties" to "extra-keys = [['ESC','TAB']]\n")
        assertTrue(hasTermuxConfig(termuxDir))
    }

    private fun environment(id: Long, runtime: RuntimeKind, profileId: String? = null) = LinuxEnvironment(
        id = id,
        distribution = Distribution.Other,
        runtime = runtime,
        storage = "",
        status = EnvironmentStatus.Ready,
        profileId = profileId,
    )

    @Test
    fun `config dir follows each runtime's session home`() {
        val filesDir = File(temporaryFolder.root, "files")
        // Termux: its bound home inside the environment directory.
        File(filesDir, "environments/3/home").mkdirs()
        assertEquals(
            File(filesDir, "environments/3/home/.termux"),
            termuxConfigDir(filesDir, environment(3, RuntimeKind.Termux), emptyList()),
        )
        // Rootfs with fake root: /root inside the rootfs.
        val rootfs = File(filesDir, "environments/5/rootfs").apply { mkdirs() }
        File(rootfs, "root").mkdirs()
        assertEquals(
            File(rootfs, "root/.termux"),
            termuxConfigDir(filesDir, environment(5, RuntimeKind.PRoot), emptyList()),
        )
        // Without fake root the session home is the rootfs itself.
        val noFakeRoot = RuntimeProfile(
            id = defaultProfileId(RuntimeKind.PRoot), runtime = RuntimeKind.PRoot, name = null, fakeRoot = false,
        )
        assertEquals(
            File(rootfs, ".termux"),
            termuxConfigDir(filesDir, environment(5, RuntimeKind.PRoot), listOf(noFakeRoot)),
        )
        // AVF keeps no files on the device; a missing home yields no directory at all.
        assertNull(termuxConfigDir(filesDir, environment(7, RuntimeKind.Avf), emptyList()))
        assertNull(termuxConfigDir(filesDir, environment(9, RuntimeKind.PRoot), emptyList()))
    }
}
