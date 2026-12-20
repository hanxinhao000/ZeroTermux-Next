package dev.zerotermux.plugins

import dev.zerotermux.common.RepairMode
import dev.zerotermux.plugins.data.PluginIntegrityRecords
import dev.zerotermux.plugins.data.PluginStateStore
import dev.zerotermux.plugins.data.PluginStates
import dev.zerotermux.plugins.data.PluginStore
import dev.zerotermux.plugins.data.PluginStoreFailure
import dev.zerotermux.plugins.data.SavedPluginState
import dev.zerotermux.plugins.data.decodeKeyLayout
import dev.zerotermux.plugins.data.encodeKeyLayout
import dev.zerotermux.plugins.deps.PluginDepNode
import dev.zerotermux.plugins.deps.PluginDependency
import dev.zerotermux.plugins.deps.UnmetDependencyReason
import dev.zerotermux.sync.SyncPluginEntry
import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginStoreTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val posix = FileSystems.getDefault().supportedFileAttributeViews().contains("posix")

    @After
    fun restoreTreePermissions() {
        // The repair flag is process-wide; a test that leaves it set would put every
        // later test — and the install-resume checks — into repair mode.
        RepairMode.exit()
        // Installed plugins are sealed without write bits; give them back so the
        // temporary folder can be deleted.
        if (posix) {
            temporaryFolder.root.restoreAccess()
        } else {
            temporaryFolder.root.walkTopDown().forEach { it.setWritable(true) }
        }
    }

    /** Restores owner write on [file], the way a tampering script would before editing. */
    private fun File.makeWritable() {
        setWritable(true)
    }

    /**
     * Puts owner access back under [file]. Each directory is chmodded before it is
     * listed, so trees stripped down to nothing can still be walked back.
     */
    private fun File.restoreAccess() {
        if (isDirectory) {
            runCatching {
                Files.setPosixFilePermissions(
                    toPath(),
                    setOf(
                        PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE,
                        PosixFilePermission.OWNER_EXECUTE,
                    ),
                )
            }
            listFiles()?.forEach { it.restoreAccess() }
        } else {
            runCatching {
                Files.setPosixFilePermissions(
                    toPath(),
                    setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                )
            }
        }
    }

    private lateinit var pluginsRoot: File
    private lateinit var dataRoot: File
    private lateinit var states: MemoryPluginStateStore
    private var zipCounter = 0

    private fun newStore(): PluginStore {
        pluginsRoot = File(temporaryFolder.root, "plugins")
        dataRoot = File(temporaryFolder.root, "plugin-data")
        states = MemoryPluginStateStore()
        return PluginStore(pluginsRoot, dataRoot, states)
    }

    private class MemoryPluginStateStore : PluginStateStore {
        var states = mutableMapOf<String, SavedPluginState>()
        var integrity = mutableMapOf<String, Map<String, String>>()
        var statesUnreadable = false
        var integrityUnreadable = false
        val selections = mutableMapOf<String, String>()
        val toggles = mutableMapOf<String, Boolean>()
        var stateWrites = 0
        var integrityWrites = 0

        override fun readStates(): PluginStates =
            if (statesUnreadable) PluginStates.Unreadable else PluginStates.Loaded(states.toMap())
        override fun writeStates(states: Map<String, SavedPluginState>) {
            stateWrites++
            this.states = states.toMutableMap()
        }
        override fun readIntegrity(): PluginIntegrityRecords =
            if (integrityUnreadable) {
                PluginIntegrityRecords.Unreadable
            } else {
                PluginIntegrityRecords.Loaded(integrity.mapValues { it.value.toMap() })
            }
        override fun writeIntegrity(integrity: Map<String, Map<String, String>>) {
            integrityWrites++
            this.integrity = integrity.mapValues { it.value.toMap() }.toMutableMap()
        }
        override fun readSelection(key: String): String? = selections[key]
        override fun writeSelection(key: String, value: String?) {
            if (value == null) selections.remove(key) else selections[key] = value
        }
        override fun readToggle(key: String): Boolean? = toggles[key]
        override fun writeToggle(key: String, value: Boolean?) {
            if (value == null) toggles.remove(key) else toggles[key] = value
        }
    }

    private fun manifestJson(
        version: String,
        minAppVersion: Int = 1,
        contributes: String = "",
        dependencies: String = "",
    ): String = """
        {"schema":2,"id":"dev.example.test","version":"$version","minAppVersion":$minAppVersion,
         "name":{"en":"Test $version"},"summary":{"en":"Test plugin"},
         "description":{"en":"A test plugin"},"developer":"Tester","license":"MIT",
         "source":"https://example.com/test"$contributes$dependencies}
    """.trimIndent()

    private fun pluginZip(
        version: String,
        contributes: String = "",
        files: Map<String, String> = emptyMap(),
        minAppVersion: Int = 1,
        dependencies: String = "",
    ): File {
        val file = File(temporaryFolder.root, "plugin-${zipCounter++}.ztplugin")
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("plugin.json"))
            zip.write(manifestJson(version, minAppVersion, contributes, dependencies).toByteArray())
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
    fun awaitLoadedReturnsOnceAColdStartHasListedTheInstalledPlugins() = runBlocking {
        val first = newStore()
        first.refresh()
        assertTrue(first.importPackage(pluginZip("1.0.0")) is PluginImportResult.Installed)

        // A new process: the plugin is on disk, but only the first scan can say so. A job
        // reading the list before awaitLoaded saw none and cancelled or skipped the task.
        val coldStart = PluginStore(pluginsRoot, dataRoot, states)
        withTimeout(10_000) { coldStart.awaitLoaded() }

        assertEquals("dev.example.test", coldStart.plugins.value.single().id)
    }

    @Test
    fun importPackageParsesStyleFilesAndSelectionsPersist() = runBlocking {
        val store = newStore()
        store.refresh()
        store.importPackage(pluginZip("1.0.0", styleContributes, styleFiles))

        val scheme = store.colorSchemes.value.single()
        assertEquals("dev.example.test/dark", scheme.key)
        assertEquals("Dark", scheme.name.texts["en"])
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
        val store = newStore()
        store.refresh()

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

        // Repair mode disables every installed plugin.
        store.disableAll()
        assertTrue(store.plugins.value.none { it.enabled })
        assertTrue(store.installed.value.values.none { it.enabled })
    }

    @Test
    fun unreadableStatesFreezeWritesAndReportFailure() = runBlocking {
        pluginsRoot = File(temporaryFolder.root, "plugins")
        dataRoot = File(temporaryFolder.root, "plugin-data")
        states = MemoryPluginStateStore().apply { statesUnreadable = true }
        val store = PluginStore(pluginsRoot, dataRoot, states)
        store.refresh()

        val result = store.importPackage(pluginZip("1.0.0"))
        assertTrue(result is PluginImportResult.Installed)

        // The session still sees the install, but persisting the state map would write
        // "{}"-plus-one-entry over the unreadable stored choices, so the write is frozen.
        assertEquals(0, states.stateWrites)
        assertEquals(setOf(PluginStoreFailure.StatesUnreadable), store.storeFailures.value)
    }

    @Test
    fun unreadableIntegrityFreezesWritesAndReportFailure() = runBlocking {
        pluginsRoot = File(temporaryFolder.root, "plugins")
        dataRoot = File(temporaryFolder.root, "plugin-data")
        states = MemoryPluginStateStore().apply { integrityUnreadable = true }
        val store = PluginStore(pluginsRoot, dataRoot, states)
        store.refresh()

        val result = store.importPackage(pluginZip("1.0.0"))
        assertTrue(result is PluginImportResult.Installed)

        // Same freeze for the install-time hashes: writing the in-memory map back would
        // replace the unreadable records and switch off every plugin's tamper check.
        assertEquals(0, states.integrityWrites)
        assertEquals(setOf(PluginStoreFailure.IntegrityUnreadable), store.storeFailures.value)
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
    fun uninstallDropsThePluginEntryRecords() = runBlocking {
        val store = newStore()
        store.refresh()
        store.importPackage(pluginZip("1.0.0"))
        val dropped = mutableListOf<String>()
        store.entryCleanup = { dropped += it }

        withTimeout(5_000) { store.uninstall("dev.example.test").join() }
        assertEquals(listOf("dev.example.test"), dropped)
    }

    @Test
    fun uninstallKeepsStateWhenPackageSurvives() = runBlocking {
        assumeTrue(posix)
        val store = newStore()
        store.refresh()
        store.importPackage(pluginZip("1.0.0"))
        store.setEnabled("dev.example.test", false)

        // A plugin directory that cannot be unlinked — its parent loses the write bit —
        // must keep its saved state: removing the state anyway would let the surviving
        // plugin rescan as enabled.
        val pluginDir = File(pluginsRoot, "dev.example.test")
        val ownerReadExecute = setOf(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_EXECUTE,
        )
        val ownerAll = setOf(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
            PosixFilePermission.OWNER_EXECUTE,
        )
        Files.setPosixFilePermissions(pluginsRoot.toPath(), ownerReadExecute)
        val dropped = mutableListOf<String>()
        store.entryCleanup = { dropped += it }
        try {
            store.uninstall("dev.example.test").join()
        } finally {
            Files.setPosixFilePermissions(pluginsRoot.toPath(), ownerAll)
        }
        assertTrue(dropped.isEmpty())

        // Only the top directory's own unlink can fail now — the delete restores owner
        // bits inside the tree — so what survives is an emptied package directory, kept
        // for the retry that removes it together with the data directory.
        assertTrue(pluginDir.isDirectory)
        assertEquals(false, states.states["dev.example.test"]?.enabled)
        store.refresh()
        assertTrue(store.plugins.value.none { it.id == "dev.example.test" })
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
    fun importRejectsMissingDependencyAndLeavesDiskClean() = runBlocking {
        val store = newStore()
        store.refresh()

        // A dependency neither installed plugins nor the download manifest can supply
        // blocks the install before anything touches disk.
        val result = store.importPackage(
            pluginZip(
                "1.0.0",
                dependencies = ""","dependencies":[{"id":"dev.example.ghost","minVersion":"1.0.0"}]""",
            ),
        )
        assertTrue(result is PluginImportResult.DependenciesUnmet)
        val unmet = (result as PluginImportResult.DependenciesUnmet).unmet
        assertEquals("dev.example.ghost", unmet.single().dependency.pluginId)
        assertEquals(UnmetDependencyReason.NotFound, unmet.single().reason)
        assertTrue(store.plugins.value.isEmpty())
        assertTrue(pluginsRoot.listFiles().isNullOrEmpty())
    }

    @Test
    fun importRejectsDependencyBelowMinimumVersion() = runBlocking {
        val store = newStore()
        store.refresh()

        // The manifest offers the dependency but only below the declared minimum.
        val result = store.importPackage(
            pluginZip(
                "1.0.0",
                dependencies = ""","dependencies":[{"id":"dev.example.dep","minVersion":"2.0.0"}]""",
            ),
            catalog = listOf(PluginDepNode("dev.example.dep", "1.0.0")),
        )
        assertTrue(result is PluginImportResult.DependenciesUnmet)
        val unmet = (result as PluginImportResult.DependenciesUnmet).unmet
        assertEquals("dev.example.dep", unmet.single().dependency.pluginId)
        assertEquals(UnmetDependencyReason.VersionTooLow("1.0.0"), unmet.single().reason)
        assertTrue(store.plugins.value.isEmpty())
        assertTrue(pluginsRoot.listFiles().isNullOrEmpty())
    }

    @Test
    fun importRejectsCircularDependencyChain() = runBlocking {
        val store = newStore()
        store.refresh()

        // The catalog copy of dev.example.dep declares a dependency back on the
        // package being installed, so no install order exists.
        val result = store.importPackage(
            pluginZip(
                "1.0.0",
                dependencies = ""","dependencies":[{"id":"dev.example.dep","minVersion":"1.0.0"}]""",
            ),
            catalog = listOf(
                PluginDepNode(
                    "dev.example.dep",
                    "1.0.0",
                    listOf(PluginDependency("dev.example.test", "1.0.0")),
                ),
            ),
        )
        assertTrue(result is PluginImportResult.DependenciesUnmet)
        val unmet = (result as PluginImportResult.DependenciesUnmet).unmet
        assertEquals(
            UnmetDependencyReason.Circular(
                listOf("dev.example.test", "dev.example.dep", "dev.example.test"),
            ),
            unmet.single().reason,
        )
        assertTrue(store.plugins.value.isEmpty())
        assertTrue(pluginsRoot.listFiles().isNullOrEmpty())
    }

    @Test
    fun importInstallsWhenCatalogSatisfiesDependencies() = runBlocking {
        val store = newStore()
        store.refresh()

        // A catalog-satisfiable dependency does not block the import; installing the
        // dependency packages themselves is the confirm flow's job, so the target
        // lands while the dependency stays absent.
        val result = store.importPackage(
            pluginZip(
                "1.0.0",
                dependencies = ""","dependencies":[{"id":"dev.example.dep","minVersion":"1.0.0"}]""",
            ),
            catalog = listOf(PluginDepNode("dev.example.dep", "1.0.0")),
        )
        assertTrue(result is PluginImportResult.Installed)
        assertEquals(listOf("dev.example.test"), store.plugins.value.map { it.id })
    }

    @Test
    fun importRejectsBadDataFileWithDetail() = runBlocking {
        val store = newStore()
        store.refresh()

        // Install-time validation rejects the whole package and names the file and kind.
        val rejected = store.importPackage(
            pluginZip(
                "1.0.0",
                """, "contributes": {
                    "colorSchemes": [{"id": "bad", "name": {"en": "Bad"}, "file": "colors/bad.json"}]
                }""",
                mapOf("colors/bad.json" to "not json"),
            ),
        )
        assertTrue(rejected is PluginImportResult.Rejected)
        val failure = rejected as PluginImportResult.Rejected
        assertEquals(PluginRejectReason.InvalidManifest, failure.reason)
        assertEquals(
            PluginRejectDetail.InvalidDataFile("colors/bad.json", PluginDataFileKind.ColorScheme),
            failure.detail,
        )
        assertTrue(store.plugins.value.isEmpty())

        // The confirm-page inspection reports the same detail.
        val inspected = store.inspectPackage(
            pluginZip(
                "1.0.0",
                """, "contributes": {
                    "extraKeys": [{"id": "bad", "name": {"en": "Bad"}, "file": "keys/bad.json"}]
                }""",
                mapOf("keys/bad.json" to """{"rows":[[{"key":"ESC"}]]}"""),
            ),
        )
        assertTrue(inspected is PluginInspection.Rejected)
        val inspection = inspected as PluginInspection.Rejected
        assertEquals(PluginRejectReason.InvalidManifest, inspection.reason)
        assertEquals(
            PluginRejectDetail.InvalidDataFile("keys/bad.json", PluginDataFileKind.KeyLayout),
            inspection.detail,
        )
    }

    @Test
    fun brokenDataFilesOnlyDropTheirContribution() = runBlocking {
        val store = newStore()
        store.refresh()
        // A version directory planted on disk bypasses install checks; the scan still
        // parses data files leniently and drops only the broken contribution.
        val pluginDir = File(pluginsRoot, "dev.example.test")
        val versionDir = File(pluginDir, "1.0.0")
        File(versionDir, "colors").mkdirs()
        File(versionDir, "plugin.json").writeText(
            manifestJson(
                "1.0.0",
                contributes = """, "contributes": {
                    "colorSchemes": [
                        {"id": "good", "name": {"en": "Good"}, "file": "colors/good.json"},
                        {"id": "bad", "name": {"en": "Bad"}, "file": "colors/bad.json"}
                    ]
                }""",
            ),
        )
        File(versionDir, "colors/good.json").writeText(
            """{"foreground":"#FFFFFF","background":"#000000","ansi":["#000000","#111111","#222222","#333333","#444444","#555555","#666666","#777777","#888888","#999999","#AAAAAA","#BBBBBB","#CCCCCC","#DDDDDD","#EEEEEE","#FFFFFF"]}""",
        )
        File(versionDir, "colors/bad.json").writeText("not json")
        File(pluginDir, "current").writeText("1.0.0")
        store.refresh()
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
        val repairStore = PluginStore(pluginsRoot, dataRoot, states, repairMode = true)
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
    fun `repair mode lists reads and changes installed plugins without scanning`() = runBlocking {
        val installer = newStore()
        installer.refresh()
        installer.importPackage(pluginZip("1.0.0"))
        installer.importPackage(pluginZip("2.0.0"))

        val store = PluginStore(pluginsRoot, dataRoot, states, repairMode = true)
        store.refresh()
        val listed = store.repairPlugins(listOf("dev.example.test", "dev.example.gone")).single()
        assertEquals("2.0.0", listed.version)
        assertEquals("1.0.0", listed.previousVersion)
        assertTrue(listed.enabled)

        // The published list stays empty throughout: nothing is scanned while repairing.
        store.setEnabled("dev.example.test", false)
        assertFalse(store.repairPlugins(null).single().enabled)
        assertTrue(store.rollback("dev.example.test"))
        val rolledBack = store.repairPlugins(null).single()
        assertEquals("1.0.0", rolledBack.version)
        assertNull(rolledBack.previousVersion)
        assertTrue(store.plugins.value.isEmpty())

        withTimeout(5_000) { store.uninstall("dev.example.test").join() }
        assertTrue(store.repairPlugins(null).isEmpty())
    }

    @Test
    fun `resetting terminal settings restores the defaults`() = runBlocking {
        val store = newStore()
        store.refresh()
        store.selectColorScheme("builtin/x")
        store.selectKeyLayout("builtin/y")
        store.setCursorBlink(false)
        store.setBarDark(true)
        store.setFontSize(20)
        store.setScrollbackLines(5000)
        store.setAccessibilityControls(true)

        store.resetTerminalSettings()

        assertNull(store.colorSelection.value)
        assertNull(store.keySelection.value)
        assertNull(store.customColors.value)
        assertTrue(store.cursorBlink.value)
        assertFalse(store.barDark.value)
        assertEquals(DEFAULT_TERMINAL_FONT_SIZE, store.fontSize.value)
        assertEquals(DEFAULT_SCROLLBACK_LINES, store.scrollbackLines.value)
        // The review controls are left alone: someone may need them to use the screen.
        assertTrue(store.accessibilityControls.value)
    }

    @Test
    fun `enter and exit repair move the process repair flag`() = runBlocking {
        RepairMode.exit()
        val installer = newStore()
        installer.refresh()
        installer.importPackage(pluginZip("1.0.0"))

        // A store built normally enters repair on a warm start: both the dormant
        // state and the process flag the backends gate on move together.
        val store = PluginStore(pluginsRoot, dataRoot, states)
        store.refresh()
        store.enterRepair()
        assertTrue(RepairMode.requested)
        assertTrue(store.plugins.value.isEmpty())

        withTimeout(5_000) { store.exitRepair().join() }
        assertFalse(RepairMode.requested)
        assertEquals("dev.example.test", store.plugins.value.single().id)
    }

    @Test
    fun `exit repair clears the flag a repair launch set`() = runBlocking {
        // A cold repair launch sets the flag before the store exists; the dormant
        // store's exit is the only place that can clear it again.
        RepairMode.enterManually()
        try {
            newStore()
            val repairStore = PluginStore(
                pluginsRoot, dataRoot, states, repairMode = true,
            )
            repairStore.refresh()
            withTimeout(5_000) { repairStore.exitRepair().join() }
            assertFalse(RepairMode.requested)
        } finally {
            RepairMode.exit()
        }
    }

    @Test
    fun applySyncedOnlyTouchesInstalledPluginsAndNeverInRepair() = runBlocking {
        val store = newStore()
        store.refresh()
        store.importPackage(pluginZip("1.0.0"))

        // The remote disables the installed plugin and names one this device never had.
        store.applySynced(
            listOf(
                SyncPluginEntry("dev.example.test", "1.0.0", enabled = false),
                SyncPluginEntry("dev.example.remote-only", "2.0.0", enabled = false),
            ),
        )

        assertFalse(store.plugins.value.single().enabled)
        assertEquals(false, states.states["dev.example.test"]?.enabled)
        // No dormant state survives for a plugin this device does not have.
        assertFalse(states.states.containsKey("dev.example.remote-only"))

        // Repair mode's disable-all must survive a sync: nothing is applied then.
        store.disableAll()
        store.enterRepair()
        store.applySynced(listOf(SyncPluginEntry("dev.example.test", "1.0.0", enabled = true)))
        assertEquals(false, states.states["dev.example.test"]?.enabled)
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

    @Test
    fun installedPluginFilesLoseWritePermission() = runBlocking {
        assumeTrue(posix)
        val store = newStore()
        store.refresh()
        store.importPackage(pluginZip("1.0.0", styleContributes, styleFiles))

        val versionDir = File(pluginsRoot, "dev.example.test/1.0.0")
        assertFalse(File(versionDir, "plugin.json").canWrite())
        assertFalse(File(versionDir, "colors/dark.json").canWrite())
        assertFalse(versionDir.canWrite())
        // The app still reads everything it needs.
        assertTrue(File(versionDir, "plugin.json").canRead())
        assertTrue(File(versionDir, "colors/dark.json").canRead())
    }

    @Test
    fun changedManifestDisablesPlugin() = runBlocking {
        val store = newStore()
        store.refresh()
        store.importPackage(pluginZip("1.0.0"))
        assertTrue(store.plugins.value.single().enabled)

        // A still-parseable manifest keeps the plugin visible so the page can explain.
        File(pluginsRoot, "dev.example.test/1.0.0/plugin.json").apply {
            makeWritable()
            writeText(manifestJson("1.0.0").replace("Test plugin", "Changed plugin"))
        }
        store.refresh()

        val plugin = store.plugins.value.single()
        assertTrue(plugin.tampered)
        assertFalse(plugin.enabled)
        // The saved choice is untouched: fixing the files brings the plugin back as it was.
        assertEquals(true, states.states["dev.example.test"]?.enabled)
    }

    @Test
    fun schemaOneInstallStaysListedNeedingAnUpdate() = runBlocking {
        val store = newStore()
        store.refresh()
        store.importPackage(pluginZip("1.0.0"))
        assertTrue(store.plugins.value.single().enabled)

        // A plugin installed by an older app carries schema 1: it parses nowhere now,
        // but the integrity record proves it was installed, so it stays listed —
        // disabled, flagged outdatedSchema, and not reported tampered.
        File(pluginsRoot, "dev.example.test/1.0.0/plugin.json").apply {
            makeWritable()
            writeText(
                manifestJson("1.0.0").replace("\"schema\":2", "\"schema\":1"),
            )
        }
        store.refresh()

        val plugin = store.plugins.value.single()
        assertTrue(plugin.outdatedSchema)
        assertFalse(plugin.tampered)
        assertFalse(plugin.enabled)
    }

    @Test
    fun unparseableManifestStaysVisibleAsTampered() = runBlocking {
        val store = newStore()
        store.refresh()
        store.importPackage(pluginZip("1.0.0"))
        assertTrue(store.plugins.value.single().enabled)

        // Corruption past parsing must not make the plugin silently disappear:
        // it stays listed, disabled, with the tampered reason.
        File(pluginsRoot, "dev.example.test/1.0.0/plugin.json").apply {
            makeWritable()
            writeText("{ not json")
        }
        store.refresh()

        val plugin = store.plugins.value.single()
        assertEquals("dev.example.test", plugin.manifest.id)
        assertTrue(plugin.tampered)
        assertFalse(plugin.enabled)
    }

    @Test
    fun changedScriptFileDisablesPlugin() = runBlocking {
        val store = newStore()
        store.refresh()
        store.importPackage(
            pluginZip(
                "1.0.0",
                """, "contributes": {"terminalActions": [
                    {"id": "run", "title": {"en": "Run"}, "script": "scripts/run.sh"}
                ]}""",
                mapOf("scripts/run.sh" to "#!/bin/sh\nexit 0\n"),
            ),
        )
        assertTrue(store.plugins.value.single().enabled)

        File(pluginsRoot, "dev.example.test/1.0.0/scripts/run.sh").apply {
            makeWritable()
            appendText("echo owned\n")
        }
        store.refresh()

        val plugin = store.plugins.value.single()
        assertTrue(plugin.tampered)
        assertFalse(plugin.enabled)
    }

    @Test
    fun reinstallingRestoresTamperedPlugin() = runBlocking {
        val store = newStore()
        store.refresh()
        store.importPackage(pluginZip("1.0.0"))
        File(pluginsRoot, "dev.example.test/1.0.0/plugin.json").apply {
            makeWritable()
            writeText(manifestJson("1.0.0").replace("Test plugin", "Changed plugin"))
        }
        store.refresh()
        assertFalse(store.plugins.value.single().enabled)

        // The same package again: new files, new hash, the plugin works as before.
        assertTrue(store.importPackage(pluginZip("1.0.0")) is PluginImportResult.Installed)
        val plugin = store.plugins.value.single()
        assertFalse(plugin.tampered)
        assertTrue(plugin.enabled)
    }

    @Test
    fun rollbackOntoTamperedVersionStaysDisabled() = runBlocking {
        val store = newStore()
        store.refresh()
        store.importPackage(pluginZip("1.0.0"))
        store.importPackage(pluginZip("2.0.0"))
        assertEquals("2.0.0", store.plugins.value.single().manifest.version)

        // The kept rollback copy was changed while it waited.
        File(pluginsRoot, "dev.example.test/1.0.0/plugin.json").apply {
            makeWritable()
            writeText(manifestJson("1.0.0").replace("Test plugin", "Changed plugin"))
        }
        assertTrue(store.rollback("dev.example.test"))

        val plugin = store.plugins.value.single()
        assertEquals("1.0.0", plugin.manifest.version)
        assertTrue(plugin.tampered)
        assertFalse(plugin.enabled)
    }

    @Test
    fun uninstallRemovesTamperedPlugin() = runBlocking {
        val store = newStore()
        store.refresh()
        store.importPackage(pluginZip("1.0.0"))
        File(pluginsRoot, "dev.example.test/1.0.0/plugin.json").apply {
            makeWritable()
            writeText(manifestJson("1.0.0").replace("Test plugin", "Changed plugin"))
        }
        store.refresh()
        assertTrue(store.plugins.value.single().tampered)

        withTimeout(5_000) { store.uninstall("dev.example.test").join() }
        assertTrue(store.plugins.value.isEmpty())
        assertFalse(File(pluginsRoot, "dev.example.test").exists())
        assertTrue(states.integrity.isEmpty())
    }

    @Test
    fun pluginWithoutRecordIsBaselinedThenVerified() = runBlocking {
        val store = newStore()
        store.refresh()
        // A plugin directory arranged by hand, as installs from before integrity
        // records looked: no hash on record, so the first scan baselines it.
        val versionDir = File(pluginsRoot, "dev.example.legacy/1.0.0")
        versionDir.mkdirs()
        File(versionDir, "plugin.json").writeText(
            manifestJson("1.0.0").replace("dev.example.test", "dev.example.legacy"),
        )
        File(pluginsRoot, "dev.example.legacy/current").writeText("1.0.0")
        store.refresh()

        var plugin = store.plugins.value.single()
        assertFalse(plugin.tampered)
        assertTrue(plugin.enabled)
        assertTrue(states.integrity["dev.example.legacy"]?.containsKey("1.0.0") == true)

        File(versionDir, "plugin.json").writeText(
            manifestJson("1.0.0").replace("dev.example.test", "dev.example.legacy")
                .replace("Test plugin", "Changed plugin"),
        )
        store.refresh()
        plugin = store.plugins.value.single()
        assertTrue(plugin.tampered)
        assertFalse(plugin.enabled)
    }

    @Test
    fun unrecordedVersionDirDisablesPlugin() = runBlocking {
        val store = newStore()
        store.refresh()
        store.importPackage(pluginZip("1.0.0"))
        assertTrue(store.plugins.value.single().enabled)

        // A version directory the app never installed — planted files plus a rewritten
        // pointer — must not pick up a baseline hash on the next scan.
        val planted = File(pluginsRoot, "dev.example.test/9.9.9")
        planted.mkdirs()
        File(planted, "plugin.json").writeText(manifestJson("9.9.9"))
        File(pluginsRoot, "dev.example.test/current").writeText("9.9.9")
        store.refresh()

        val plugin = store.plugins.value.single()
        assertEquals("9.9.9", plugin.manifest.version)
        assertTrue(plugin.tampered)
        assertFalse(plugin.enabled)
        assertNull(states.integrity["dev.example.test"]?.get("9.9.9"))
    }

    @Test
    fun appliedKeyLayoutLiesOverTheSelectionAndPersists() = runBlocking {
        val rows = listOf(listOf("ESC", "CTRL"), listOf("/"))
        val store = newStore()
        store.refresh()
        assertNull(store.appliedKeyLayout.value)

        store.applyKeyLayout(rows)

        // It is not a selectable layout: the list holds plugin contributions only.
        assertTrue(store.keyLayouts.value.isEmpty())
        assertEquals(rows, store.appliedKeyLayout.value)
        assertNull(store.keySelection.value)
        assertEquals(encodeKeyLayout(rows), states.selections["applied_key_layout"])

        // The applied rows survive a restart and a rescan, like custom colors do.
        val restarted = PluginStore(pluginsRoot, dataRoot, states)
        restarted.refresh()
        assertEquals(rows, restarted.appliedKeyLayout.value)
        assertTrue(restarted.keyLayouts.value.isEmpty())

        // Applying again replaces them, and a plugin layout installed later is still listed alone.
        val other = listOf(listOf("TAB"))
        store.applyKeyLayout(other)
        assertEquals(other, store.appliedKeyLayout.value)
        store.importPackage(pluginZip("1.0.0", styleContributes, styleFiles))
        store.refresh()
        assertEquals(listOf("dev.example.test/dev"), store.keyLayouts.value.map { it.key })
    }

    @Test
    fun choosingALayoutOrTheDefaultEndsWhatWasApplied() = runBlocking {
        val store = newStore()
        store.refresh()
        store.applyKeyLayout(listOf(listOf("ESC")))

        store.selectKeyLayout("dev.example.test/dev")
        assertNull(store.appliedKeyLayout.value)
        assertNull(states.selections["applied_key_layout"])
        assertEquals("dev.example.test/dev", store.keySelection.value)

        store.applyKeyLayout(listOf(listOf("ESC")))
        assertNull(store.keySelection.value)
        assertNull(states.selections["extra_keys_layout"])

        store.applyKeyLayout(listOf(listOf("TAB")))
        store.resetTerminalSettings()
        assertNull(store.appliedKeyLayout.value)
        assertNull(states.selections["applied_key_layout"])
    }

    @Test
    fun theRemovedTermuxConfigLayoutIsDeletedOnStart() = runBlocking {
        newStore()
        // What the removed `.termux` import left behind: its rows and the selection naming them.
        states.selections["terminal_config_key_layout"] = encodeKeyLayout(listOf(listOf("ESC")))
        states.selections["extra_keys_layout"] = "builtin/termux-config"
        states.selections["terminal_color_scheme"] = "builtin/dark"

        val store = PluginStore(pluginsRoot, dataRoot, states)
        store.refresh()

        assertNull(states.selections["terminal_config_key_layout"])
        assertNull(states.selections["extra_keys_layout"])
        assertNull(store.keySelection.value)
        assertNull(store.appliedKeyLayout.value)
        // Everything else the person chose stays.
        assertEquals("builtin/dark", states.selections["terminal_color_scheme"])
    }

    @Test
    fun aPluginLayoutSelectionSurvivesTheCleanup() = runBlocking {
        newStore()
        states.selections["extra_keys_layout"] = "dev.example.test/dev"
        val store = PluginStore(pluginsRoot, dataRoot, states)
        store.refresh()
        assertEquals("dev.example.test/dev", store.keySelection.value)
    }

    @Test
    fun keyLayoutCodecRoundTripsAndRejectsJunk() {
        val rows = listOf(listOf("ESC", "CTRL", " "), listOf("/"), emptyList())
        assertEquals(rows, decodeKeyLayout(encodeKeyLayout(rows)))
        assertNull(decodeKeyLayout("not json"))
        assertNull(decodeKeyLayout("""{"rows":[]}"""))
        assertNull(decodeKeyLayout("""[["""))
    }
}
