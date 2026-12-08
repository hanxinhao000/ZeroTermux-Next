package dev.zerotermux.plugins

import dev.zerotermux.plugins.data.PluginStateStore
import dev.zerotermux.plugins.data.PluginStore
import dev.zerotermux.plugins.data.SavedPluginState
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginStoreTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var pluginsRoot: File
    private lateinit var dataRoot: File
    private lateinit var states: MemoryPluginStateStore
    private var zipCounter = 0

    private fun newStore(showExamples: Boolean = false): PluginStore {
        pluginsRoot = File(temporaryFolder.root, "plugins")
        dataRoot = File(temporaryFolder.root, "plugin-data")
        states = MemoryPluginStateStore()
        return PluginStore(pluginsRoot, dataRoot, states, showExamples)
    }

    private class MemoryPluginStateStore : PluginStateStore {
        var states = mutableMapOf<String, SavedPluginState>()
        val selections = mutableMapOf<String, String>()

        override fun readStates(): Map<String, SavedPluginState> = states.toMap()
        override fun writeStates(states: Map<String, SavedPluginState>) {
            this.states = states.toMutableMap()
        }
        override fun readSelection(key: String): String? = selections[key]
        override fun writeSelection(key: String, value: String?) {
            if (value == null) selections.remove(key) else selections[key] = value
        }
    }

    private fun manifestJson(
        version: String,
        minAppVersion: Int = 1,
        contributes: String = "",
    ): String = """
        {"schema":1,"id":"dev.example.test","version":"$version","minAppVersion":$minAppVersion,
         "name":{"en":"Test $version"},"summary":{"en":"Test plugin"},
         "description":{"en":"A test plugin"},"developer":"Tester","license":"MIT",
         "source":"https://example.com/test"$contributes}
    """.trimIndent()

    private fun pluginZip(
        version: String,
        contributes: String = "",
        files: Map<String, String> = emptyMap(),
        minAppVersion: Int = 1,
    ): File {
        val file = File(temporaryFolder.root, "plugin-${zipCounter++}.ztplugin")
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("plugin.json"))
            zip.write(manifestJson(version, minAppVersion, contributes).toByteArray())
            zip.closeEntry()
            for ((name, content) in files) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
        }
        return file
    }

    private val styleContributes = """, "contributes": {
        "colorSchemes": [{"id": "dark", "name": {"en": "Dark"}, "file": "colors/dark.json"}],
        "extraKeys": [{"id": "dev", "name": {"en": "Dev"}, "file": "keys/dev.json"}]
    }"""

    private val styleFiles = mapOf(
        "colors/dark.json" to """{"foreground":"#E4E4EA","background":"#1B1B22","ansi":["#000000","#111111","#222222","#333333","#444444","#555555","#666666","#777777","#888888","#999999","#AAAAAA","#BBBBBB","#CCCCCC","#DDDDDD","#EEEEEE","#FFFFFF"]}""",
        "keys/dev.json" to """{"rows":[["ESC","CTRL"],["/"]]}""",
    )

    @Test
    fun importPackageInstallsAndExposesState() = runBlocking {
        val store = newStore()
        store.refresh()

        val result = store.importPackage(pluginZip("1.0.0"))
        assertTrue(result is PluginImportResult.Installed)
        assertEquals("dev.example.test", (result as PluginImportResult.Installed).pluginId)

        val plugin = store.plugins.value.single()
        assertEquals("1.0.0", plugin.manifest.version)
        assertTrue(plugin.enabled)
        assertNull(plugin.environments)
        assertNull(plugin.previousVersion)
        assertEquals(plugin.install, store.installed.value["dev.example.test"])
        assertTrue(File(pluginsRoot, "dev.example.test/1.0.0/plugin.json").isFile)
        // The writable data directory is only created when a script first runs.
        assertFalse(File(dataRoot, "dev.example.test").exists())
    }

    @Test
    fun importPackageParsesStyleFilesAndSelectionsPersist() = runBlocking {
        val store = newStore()
        store.refresh()
        store.importPackage(pluginZip("1.0.0", styleContributes, styleFiles))

        val scheme = store.colorSchemes.value.single()
        assertEquals("dev.example.test/dark", scheme.key)
        assertEquals("Dark", scheme.name.en)
        assertEquals(0xFFE4E4EA.toInt(), scheme.colors.foreground)
        val layout = store.keyLayouts.value.single()
        assertEquals("dev.example.test/dev", layout.key)
        assertEquals(listOf(listOf("ESC", "CTRL"), listOf("/")), layout.rows)

        store.selectColorScheme(scheme.key)
        store.selectKeyLayout(layout.key)
        assertEquals(scheme.key, store.colorSelection.value)
        assertEquals(layout.key, store.keySelection.value)
        assertEquals(scheme.key, states.selections["terminal_color_scheme"])
        assertEquals(layout.key, states.selections["extra_keys_layout"])

        // A disabled plugin contributes nothing.
        store.setEnabled("dev.example.test", false)
        assertTrue(store.colorSchemes.value.isEmpty())
        assertTrue(store.keyLayouts.value.isEmpty())
        // The selection itself survives; it resolves to nothing while the plugin is off.
        assertEquals(scheme.key, store.colorSelection.value)

        store.setEnabled("dev.example.test", true)
        assertEquals(1, store.colorSchemes.value.size)

        store.selectColorScheme(null)
        store.selectKeyLayout(null)
        assertNull(store.colorSelection.value)
        assertNull(states.selections["terminal_color_scheme"])
    }

    @Test
    fun enableDisableScopeAndRepairPersist() = runBlocking {
        val store = newStore(showExamples = true)
        store.refresh()
        // Example installs and real plugins share the installed map.
        assertTrue("colors" in store.installed.value)

        store.importPackage(pluginZip("1.0.0"))
        store.setEnabled("dev.example.test", false)
        assertFalse(store.plugins.value.single().enabled)
        assertFalse(store.installed.value.getValue("dev.example.test").enabled)
        assertEquals(false, states.states["dev.example.test"]?.enabled)

        store.setScope("dev.example.test", setOf(1L, 2L))
        assertEquals(setOf(1L, 2L), store.plugins.value.single().environments)
        assertEquals(setOf(1L, 2L), states.states["dev.example.test"]?.environments)
        store.setScope("dev.example.test", null)
        assertNull(store.plugins.value.single().environments)

        // Repair mode disables real plugins and example installs alike.
        store.disableAll()
        assertTrue(store.plugins.value.none { it.enabled })
        assertTrue(store.installed.value.values.none { it.enabled })
    }

    @Test
    fun updateKeepsChoicesAndRollbackRestoresPrevious() = runBlocking {
        val store = newStore()
        store.refresh()
        store.importPackage(pluginZip("1.0.0"))
        store.setEnabled("dev.example.test", false)
        store.setScope("dev.example.test", setOf(3L))

        store.importPackage(pluginZip("2.0.0"))
        var plugin = store.plugins.value.single()
        assertEquals("2.0.0", plugin.manifest.version)
        assertEquals("1.0.0", plugin.previousVersion)
        // An update keeps the user's choices.
        assertFalse(plugin.enabled)
        assertEquals(setOf(3L), plugin.environments)

        assertTrue(store.rollback("dev.example.test"))
        plugin = store.plugins.value.single()
        assertEquals("1.0.0", plugin.manifest.version)
        assertNull(plugin.previousVersion)
        assertFalse(plugin.enabled)
        assertEquals(setOf(3L), plugin.environments)
    }

    @Test
    fun uninstallRemovesPackageDataAndState() = runBlocking {
        val store = newStore()
        store.refresh()
        store.importPackage(pluginZip("1.0.0", styleContributes, styleFiles))
        store.selectColorScheme("dev.example.test/dark")
        File(dataRoot, "dev.example.test").mkdirs()
        File(dataRoot, "dev.example.test/state.txt").writeText("kept")

        // Wait for the uninstall job itself: plugins can turn empty before installed and the
        // other derived flows publish, which a slow machine shows as a stale assertion.
        withTimeout(5_000) { store.uninstall("dev.example.test").join() }
        assertTrue(store.plugins.value.isEmpty())
        assertFalse(File(pluginsRoot, "dev.example.test").exists())
        assertFalse(File(dataRoot, "dev.example.test").exists())
        assertNull(states.states["dev.example.test"])
        assertFalse(store.installed.value.containsKey("dev.example.test"))
        assertTrue(store.colorSchemes.value.isEmpty())
        // The dangling selection resolves to nothing.
        assertEquals("dev.example.test/dark", store.colorSelection.value)
    }

    @Test
    fun uninstallKeepsStateWhenPackageSurvives() = runBlocking {
        org.junit.Assume.assumeTrue(
            java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
        )
        val store = newStore()
        store.refresh()
        store.importPackage(pluginZip("1.0.0"))
        store.setEnabled("dev.example.test", false)

        // A plugin directory that cannot be deleted must keep its saved state: removing the
        // state anyway would let the surviving plugin rescan as enabled.
        val pluginDir = File(pluginsRoot, "dev.example.test")
        pluginDir.walkTopDown().forEach { it.setWritable(false) }
        try {
            store.uninstall("dev.example.test").join()
        } finally {
            pluginDir.walkTopDown().forEach { it.setWritable(true) }
        }

        assertTrue(pluginDir.isDirectory)
        assertEquals(false, states.states["dev.example.test"]?.enabled)
        assertTrue(store.plugins.value.any { it.id == "dev.example.test" && !it.enabled })
    }

    @Test
    fun importRejectsNewerAppAndBadPackages() = runBlocking {
        val store = newStore()
        store.refresh()

        val tooNew = store.importPackage(pluginZip("1.0.0", minAppVersion = Int.MAX_VALUE))
        assertTrue(tooNew is PluginImportResult.NeedsNewerApp)
        assertEquals(Int.MAX_VALUE, (tooNew as PluginImportResult.NeedsNewerApp).minAppVersion)
        assertTrue(store.plugins.value.isEmpty())

        val notAZip = File(temporaryFolder.root, "bad.ztplugin").apply { writeText("not a zip") }
        val rejected = store.importPackage(notAZip)
        assertTrue(rejected is PluginImportResult.Rejected)
        assertEquals(PluginRejectReason.NotAZip, (rejected as PluginImportResult.Rejected).reason)
    }

    @Test
    fun brokenDataFilesOnlyDropTheirContribution() = runBlocking {
        val store = newStore()
        store.refresh()
        store.importPackage(
            pluginZip(
                "1.0.0",
                """, "contributes": {
                    "colorSchemes": [
                        {"id": "good", "name": {"en": "Good"}, "file": "colors/good.json"},
                        {"id": "bad", "name": {"en": "Bad"}, "file": "colors/bad.json"}
                    ]
                }""",
                mapOf(
                    "colors/good.json" to """{"foreground":"#FFFFFF","background":"#000000","ansi":["#000000","#111111","#222222","#333333","#444444","#555555","#666666","#777777","#888888","#999999","#AAAAAA","#BBBBBB","#CCCCCC","#DDDDDD","#EEEEEE","#FFFFFF"]}""",
                    "colors/bad.json" to "not json",
                ),
            ),
        )
        val schemes = store.colorSchemes.value
        assertEquals(1, schemes.size)
        assertEquals("dev.example.test/good", schemes.single().key)
    }

    @Test
    fun missingManifestFileSkipsPlugin() = runBlocking {
        val store = newStore()
        store.refresh()
        // A plugin directory without a parseable manifest is invisible to the store.
        val dir = File(pluginsRoot, "dev.example.broken")
        File(dir, "1.0.0").mkdirs()
        File(dir, "1.0.0/plugin.json").writeText("not json")
        File(dir, "current").writeText("1.0.0")
        store.refresh()
        assertTrue(store.plugins.value.isEmpty())
    }

    @Test
    fun repairModeNeverScansAndEnterExitToggles() = runBlocking {
        // A plugin already on disk before the store exists.
        val installer = newStore()
        installer.refresh()
        installer.importPackage(pluginZip("1.0.0", styleContributes, styleFiles))

        // A store built in repair mode publishes nothing: no plugins, no styles.
        val repairStore = PluginStore(pluginsRoot, dataRoot, states, showExamples = false, repairMode = true)
        repairStore.refresh()
        assertTrue(repairStore.plugins.value.isEmpty())
        assertTrue(repairStore.installed.value.isEmpty())
        assertTrue(repairStore.colorSchemes.value.isEmpty())
        assertTrue(repairStore.keyLayouts.value.isEmpty())

        // Leaving repair mode scans and republishes exactly what was there.
        // Wait for the rescan job itself: plugins publishes before the styles do.
        withTimeout(5_000) { repairStore.exitRepair().join() }
        assertEquals("dev.example.test", repairStore.plugins.value.single().id)
        assertEquals(1, repairStore.colorSchemes.value.size)

        // Entering again hides everything without touching saved choices.
        repairStore.enterRepair()
        assertTrue(repairStore.plugins.value.isEmpty())
        assertTrue(repairStore.colorSchemes.value.isEmpty())
        withTimeout(5_000) { repairStore.exitRepair().join() }
        assertTrue(states.states["dev.example.test"]?.enabled != false)
    }

    @Test
    fun inspectPackageReportsReadyExistingAndNewerApp() = runBlocking {
        val store = newStore()
        store.refresh()
        store.importPackage(pluginZip("1.0.0"))

        val ready = store.inspectPackage(pluginZip("2.0.0"))
        assertTrue(ready is PluginInspection.Ready)
        val inspection = ready as PluginInspection.Ready
        assertEquals("2.0.0", inspection.manifest.version)
        assertEquals("1.0.0", inspection.existing?.manifest?.version)

        val newer = store.inspectPackage(pluginZip("1.1.0", minAppVersion = Int.MAX_VALUE))
        assertTrue(newer is PluginInspection.NeedsNewerApp)
        assertEquals(Int.MAX_VALUE, (newer as PluginInspection.NeedsNewerApp).minAppVersion)

        val notAZip = File(temporaryFolder.root, "bad.ztplugin").apply { writeText("not a zip") }
        val rejected = store.inspectPackage(notAZip)
        assertTrue(rejected is PluginInspection.Rejected)
        assertEquals(PluginRejectReason.NotAZip, (rejected as PluginInspection.Rejected).reason)
    }
}
