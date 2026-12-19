package dev.zerotermux.plugins

import dev.zerotermux.plugins.data.ManifestResult
import dev.zerotermux.plugins.data.PluginIntegrity
import dev.zerotermux.plugins.data.PluginPackages
import dev.zerotermux.plugins.data.PluginPackages.PackageResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class PluginPackageTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private var zipCounter = 0

    private val manifestJson = """{"schema":2,"id":"dev.example.test","version":"1.0.0"}"""

    private fun testManifest(
        id: String = "dev.example.test",
        version: String = "1.0.0",
        contributions: PluginContributions = PluginContributions(),
    ): PluginManifest = PluginManifest(
        id = id,
        version = version,
        minAppVersion = 1,
        name = LocalizedText(mapOf("en" to "Test")),
        summary = LocalizedText(mapOf("en" to "Test plugin")),
        description = LocalizedText(mapOf("en" to "A test plugin")),
        developer = "Tester",
        license = "MIT",
        sourceUrl = "https://example.com/test",
        environments = null,
        capabilities = emptySet(),
        requires = PluginRequires(),
        contributions = contributions,
    )

    private fun parseAs(manifest: PluginManifest): (String) -> ManifestResult =
        { ManifestResult.Success(manifest) }

    private fun newZip(vararg entries: Pair<String, ByteArray?>): File {
        val file = File(temporaryFolder.root, "plugin-${zipCounter++}.ztplugin")
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((name, content) in entries) {
                zip.putNextEntry(ZipEntry(name))
                if (content != null) zip.write(content)
                zip.closeEntry()
            }
        }
        return file
    }

    /** A minimal valid package: plugin.json plus any extra entries the test needs. */
    private fun validZip(vararg extra: Pair<String, ByteArray?>): File =
        newZip("plugin.json" to manifestJson.toByteArray(), *extra)

    /** Entries filled with zero bytes, compressed on the fly so big sizes stay cheap to write. */
    private fun newBigZip(sizes: IntArray): File {
        val file = File(temporaryFolder.root, "big-${zipCounter++}.ztplugin")
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("plugin.json"))
            zip.write(manifestJson.toByteArray())
            zip.closeEntry()
            val chunk = ByteArray(1024 * 1024)
            sizes.forEachIndexed { index, size ->
                zip.putNextEntry(ZipEntry("big$index.bin"))
                var left = size
                while (left > 0) {
                    val count = minOf(left, chunk.size)
                    zip.write(chunk, 0, count)
                    left -= count
                }
                zip.closeEntry()
            }
        }
        return file
    }

    private fun newCrowdedZip(fileCount: Int): File {
        val entries = Array<Pair<String, ByteArray?>>(fileCount + 1) { index ->
            if (index == 0) {
                "plugin.json" to manifestJson.toByteArray()
            } else {
                "file${index - 1}.txt" to "x".toByteArray()
            }
        }
        return newZip(*entries)
    }

    /** Rewrites [entryName]'s central-directory record so the entry looks like a Unix symlink. */
    private fun markAsSymlink(zip: File, entryName: String) {
        val bytes = zip.readBytes()
        val eocd = bytes.size - 22
        fun u16(at: Int) = (bytes[at].toInt() and 0xFF) or
            ((bytes[at + 1].toInt() and 0xFF) shl 8)
        fun u32(at: Int) = (bytes[at].toLong() and 0xFF) or
            ((bytes[at + 1].toLong() and 0xFF) shl 8) or
            ((bytes[at + 2].toLong() and 0xFF) shl 16) or
            ((bytes[at + 3].toLong() and 0xFF) shl 24)
        var position = u32(eocd + 16).toInt()
        val end = position + u32(eocd + 12).toInt()
        while (position < end) {
            val nameLength = u16(position + 28)
            val nameStart = position + 46
            if (String(bytes, nameStart, nameLength, Charsets.UTF_8) == entryName) {
                // version made by: Unix host; external attributes: S_IFLNK | 0777
                bytes[position + 4] = 0x14
                bytes[position + 5] = 0x03
                bytes[position + 38] = 0x00
                bytes[position + 39] = 0x00
                bytes[position + 40] = 0xFF.toByte()
                bytes[position + 41] = 0xA1.toByte()
                zip.writeBytes(bytes)
                return
            }
            position = nameStart + nameLength + u16(position + 30) + u16(position + 32)
        }
        error("no central directory record for $entryName")
    }

    private fun newPluginsRoot(name: String = "plugins"): File =
        File(temporaryFolder.root, name).apply { mkdirs() }

    private fun installVersion(
        pluginsRoot: File,
        version: String,
        zip: File = validZip(),
    ) {
        val result = PluginPackages.install(zip, pluginsRoot) {
            ManifestResult.Success(testManifest(version = version))
        }
        assertTrue("install $version failed: $result", result is PackageResult.Success)
    }

    @Test
    fun inspectAcceptsValidPackage() {
        val contributions = PluginContributions(
            colorSchemes = listOf(
                ColorSchemeContribution("dark", LocalizedText(mapOf("en" to "Dark")), "colors/dark.json"),
            ),
            terminalActions = listOf(
                TerminalActionContribution(
                    id = "switch",
                    title = LocalizedText(mapOf("en" to "Switch")),
                    script = "scripts/switch.sh",
                    panel = null,
                ),
            ),
        )
        val manifest = testManifest(contributions = contributions)
        val zip = validZip(
            "colors/dark.json" to validScheme.toByteArray(),
            "scripts/switch.sh" to "#!/bin/sh\n".toByteArray(),
        )

        val result = PluginPackages.inspect(zip, parseAs(manifest))

        val success = result as PackageResult.Success
        assertEquals(manifest, success.manifest)
    }

    @Test
    fun inspectHandsManifestTextToParser() {
        var seen: String? = null
        val zip = validZip()

        val result = PluginPackages.inspect(zip) {
            seen = it
            ManifestResult.Success(testManifest())
        }

        assertTrue(result is PackageResult.Success)
        assertEquals(manifestJson, seen)
    }

    @Test
    fun inspectRejectsMissingManifest() {
        val withoutManifest = newZip("scripts/x.sh" to "x".toByteArray())
        val nestedOnly = newZip("sub/plugin.json" to manifestJson.toByteArray())

        assertEquals(
            PackageResult.MissingManifest,
            PluginPackages.inspect(withoutManifest, parseAs(testManifest())),
        )
        assertEquals(
            PackageResult.MissingManifest,
            PluginPackages.inspect(nestedOnly, parseAs(testManifest())),
        )
    }

    @Test
    fun inspectRejectsInvalidManifest() {
        val zip = validZip()

        val result = PluginPackages.inspect(zip) { ManifestResult.Failure(emptyList()) }

        assertEquals(PackageResult.InvalidManifest, result)
    }

    @Test
    fun inspectRejectsUnsafeEntryPaths() {
        listOf(
            "../evil.txt",
            "a/../evil.txt",
            "/abs.txt",
            "a\\b.txt",
            "./x.txt",
            "a//b.txt",
            "a/./b.txt",
        ).forEach { name ->
            val zip = newZip(
                "plugin.json" to manifestJson.toByteArray(),
                name to "x".toByteArray(),
            )

            val result = PluginPackages.inspect(zip, parseAs(testManifest()))

            val failure = result as PackageResult.UnsafePath
            assertEquals(name, failure.entry)
        }
    }

    @Test
    fun inspectRejectsSymlinkEntry() {
        val zip = validZip("link.sh" to "target".toByteArray())
        markAsSymlink(zip, "link.sh")

        val result = PluginPackages.inspect(zip, parseAs(testManifest()))

        val failure = result as PackageResult.SymbolicLink
        assertEquals("link.sh", failure.entry)
    }

    @Test
    fun inspectRejectsTooManyEntries() {
        val zip = newCrowdedZip(2001)

        val result = PluginPackages.inspect(zip, parseAs(testManifest()))

        val failure = result as PackageResult.TooManyEntries
        assertEquals(2002, failure.count)
    }

    @Test
    fun inspectRejectsOversizedFile() {
        val zip = newBigZip(intArrayOf(20 * 1024 * 1024 + 1))

        val result = PluginPackages.inspect(zip, parseAs(testManifest()))

        val failure = result as PackageResult.FileTooLarge
        assertEquals("big0.bin", failure.entry)
        assertTrue(failure.size > 20L * 1024 * 1024)
    }

    @Test
    fun inspectRejectsOversizedPackage() {
        // Three files just under the per-file cap still exceed the 50 MB total.
        val zip = newBigZip(intArrayOf(17 * 1024 * 1024, 17 * 1024 * 1024, 17 * 1024 * 1024))

        val result = PluginPackages.inspect(zip, parseAs(testManifest()))

        assertTrue(result is PackageResult.PackageTooLarge)
    }

    @Test
    fun inspectRejectsManifestMissingFile() {
        val contributions = PluginContributions(
            infoRows = listOf(
                InfoRowContribution("last", LocalizedText(mapOf("en" to "Last")), "scripts/last.sh"),
            ),
            runtimes = listOf(
                RuntimeContribution(
                    id = "qemu",
                    name = LocalizedText(mapOf("en" to "QEMU")),
                    create = "rt/create.sh",
                    start = "rt/start.sh",
                    stop = "rt/stop.sh",
                    status = "rt/status.sh",
                ),
            ),
        )
        val manifest = testManifest(contributions = contributions)
        val zip = validZip("scripts/last.sh" to "x".toByteArray())

        val result = PluginPackages.inspect(zip, parseAs(manifest))

        val failure = result as PackageResult.MissingFile
        assertEquals("rt/create.sh", failure.path)
    }

    // region contributed data files

    private val ansiColors =
        """["#000000","#111111","#222222","#333333","#444444","#555555","#666666","#777777","#888888","#999999","#AAAAAA","#BBBBBB","#CCCCCC","#DDDDDD","#EEEEEE","#FFFFFF"]"""
    private val validScheme = """{"foreground":"#E4E4EA","background":"#1B1B22","ansi":$ansiColors}"""
    private val validKeys = """{"rows":[["ESC","CTRL"],["/"]]}"""
    private val validSchema = """{"kind":"form","fields":[{"key":"mirror","label":{"en":"Mirror"},"type":"text"}]}"""

    private fun dataContributions() = PluginContributions(
        colorSchemes = listOf(
            ColorSchemeContribution("dark", LocalizedText(mapOf("en" to "Dark")), "colors/dark.json"),
        ),
        extraKeys = listOf(
            ExtraKeysContribution("dev", LocalizedText(mapOf("en" to "Dev")), "keys/dev.json"),
        ),
        panels = listOf(
            PanelContribution("pick", LocalizedText(mapOf("en" to "Pick")), "panels/pick.json", "scripts/pick.sh"),
        ),
    )

    private fun dataZip(
        scheme: String = validScheme,
        keys: String = validKeys,
        schema: String = validSchema,
    ): File = validZip(
        "colors/dark.json" to scheme.toByteArray(),
        "keys/dev.json" to keys.toByteArray(),
        "panels/pick.json" to schema.toByteArray(),
        "scripts/pick.sh" to "#!/bin/sh\n".toByteArray(),
    )

    @Test
    fun inspectAcceptsValidDataFiles() {
        val result = PluginPackages.inspect(dataZip(), parseAs(testManifest(contributions = dataContributions())))

        assertTrue(result is PackageResult.Success)
    }

    @Test
    fun inspectRejectsMalformedColorScheme() {
        val zip = dataZip(scheme = """{"foreground":"red","background":"#1B1B22","ansi":$ansiColors}""")

        val result = PluginPackages.inspect(zip, parseAs(testManifest(contributions = dataContributions())))

        val failure = result as PackageResult.InvalidDataFile
        assertEquals("colors/dark.json", failure.path)
        assertEquals(PluginDataFileKind.ColorScheme, failure.kind)
    }

    @Test
    fun inspectRejectsMalformedKeyLayout() {
        // Termux-style {key, popup} objects are not keys: the file is invalid as a whole.
        val zip = dataZip(keys = """{"rows":[[{"key":"ESC","popup":["a"]}]]}""")

        val result = PluginPackages.inspect(zip, parseAs(testManifest(contributions = dataContributions())))

        val failure = result as PackageResult.InvalidDataFile
        assertEquals("keys/dev.json", failure.path)
        assertEquals(PluginDataFileKind.KeyLayout, failure.kind)
    }

    @Test
    fun inspectRejectsMalformedPanelSchema() {
        val zip = dataZip(schema = """{"kind":"grid","fields":[]}""")

        val result = PluginPackages.inspect(zip, parseAs(testManifest(contributions = dataContributions())))

        val failure = result as PackageResult.InvalidDataFile
        assertEquals("panels/pick.json", failure.path)
        assertEquals(PluginDataFileKind.PanelSchema, failure.kind)
    }

    @Test
    fun inspectRejectsFirstBadDataFile() {
        // Color schemes are checked before key layouts and panel schemas.
        val zip = dataZip(scheme = "not json", keys = "not json", schema = "not json")

        val result = PluginPackages.inspect(zip, parseAs(testManifest(contributions = dataContributions())))

        val failure = result as PackageResult.InvalidDataFile
        assertEquals("colors/dark.json", failure.path)
    }

    @Test
    fun installRejectsBadDataFile() {
        val pluginsRoot = newPluginsRoot()
        val zip = dataZip(keys = """[["ok"],[1,2]]""")

        val result = PluginPackages.install(zip, pluginsRoot, parseAs(testManifest(contributions = dataContributions())))

        assertTrue(result is PackageResult.InvalidDataFile)
        assertFalse(File(pluginsRoot, "dev.example.test").exists())
    }

    // endregion

    // region contributed page files and script references

    private val validPage =
        """{"components":[{"type":"empty","id":"e","text":{"en":"Nothing"}}]}"""

    private fun pageContributions() = PluginContributions(
        pages = listOf(
            PageContribution(
                "main",
                LocalizedText(mapOf("en" to "Main")),
                "pages/main.json",
                "scripts/main.sh",
            ),
        ),
    )

    private fun pageZip(page: String = validPage): File = validZip(
        "pages/main.json" to page.toByteArray(),
        "scripts/main.sh" to "#!/bin/sh\n".toByteArray(),
    )

    @Test
    fun inspectAcceptsAValidPageFile() {
        val result = PluginPackages.inspect(pageZip(), parseAs(testManifest(contributions = pageContributions())))

        assertTrue(result is PackageResult.Success)
    }

    @Test
    fun inspectRejectsMalformedPageFile() {
        // A style field is exactly what the component model forbids.
        val bad = """{"components":[{"type":"empty","id":"e","text":{"en":"T"},"color":"red"}]}"""

        val result = PluginPackages.inspect(pageZip(bad), parseAs(testManifest(contributions = pageContributions())))

        val failure = result as PackageResult.InvalidPageFile
        assertEquals("pages/main.json", failure.path)
        assertTrue(failure.problems.any { it.location == "components[0].color" })
    }

    private fun layoutContributions() = PluginContributions(
        terminalLayouts = listOf(TerminalLayoutContribution("wide", LocalizedText(mapOf("en" to "Wide")), "layouts/wide.json")),
    )

    @Test
    fun inspectAcceptsADrawableLayoutFile() {
        val zip = validZip("layouts/wide.json" to """{"format":"terminal-layout@1","portrait":{"type":"terminal","id":"t"}}""".toByteArray())

        assertTrue(PluginPackages.inspect(zip, parseAs(testManifest(contributions = layoutContributions()))) is PackageResult.Success)
    }

    @Test
    fun inspectRejectsALayoutFileThatCannotBeDrawnAndSaysWhere() {
        // Two terminals: the tree reads, but cannot be drawn.
        val bad = """{"format":"terminal-layout@1","portrait":{"type":"column","id":"r","children":[
            {"type":"terminal","id":"a"},{"type":"terminal","id":"b"}]}}"""
        val zip = validZip("layouts/wide.json" to bad.toByteArray())

        val failure = PluginPackages.inspect(zip, parseAs(testManifest(contributions = layoutContributions()))) as PackageResult.InvalidLayoutFile

        assertEquals("layouts/wide.json", failure.path)
        assertTrue(failure.problems.first().path.startsWith("portrait"))
    }

    @Test
    fun inspectRejectsPageActionToUndeclaredTarget() {
        // The page's own id is the only target this manifest declares.
        val bad = """{"components":[{"type":"action","id":"a","title":{"en":"A"},"action":{"type":"page","page":"missing"}}]}"""

        val result = PluginPackages.inspect(pageZip(bad), parseAs(testManifest(contributions = pageContributions())))

        val failure = result as PackageResult.InvalidPageFile
        assertTrue(failure.problems.any { it.location == "components[0].action.page" })
    }

    @Test
    fun inspectAllowsInvalidOrMissingIconFileWithoutBlockingInstall() {
        val manifest = testManifest().copy(icon = "icon.svg")
        val validIconZip = validZip(
            "icon.svg" to """<svg viewBox="0 0 24 24"><path d="M0 0h24v24H0z"/></svg>""".toByteArray(),
        )
        assertTrue(PluginPackages.inspect(validIconZip, parseAs(manifest)) is PackageResult.Success)

        val badIconZip = validZip(
            "icon.svg" to """<svg viewBox="0 0 24 24"><rect width="24" height="24"/></svg>""".toByteArray(),
        )
        assertTrue(PluginPackages.inspect(badIconZip, parseAs(manifest)) is PackageResult.Success)

        val missingIconZip = validZip()
        assertTrue(PluginPackages.inspect(missingIconZip, parseAs(manifest)) is PackageResult.Success)
    }

    @Test
    fun pageFileTargetsIncludePanels() {
        // A page may navigate to a panel of the same plugin.
        val contributions = PluginContributions(
            panels = listOf(
                PanelContribution("pick", LocalizedText(mapOf("en" to "Pick")), "panels/pick.json", "scripts/pick.sh"),
            ),
            pages = listOf(
                PageContribution(
                    "main",
                    LocalizedText(mapOf("en" to "Main")),
                    "pages/main.json",
                    "scripts/main.sh",
                ),
            ),
        )
        val page = """{"components":[{"type":"action","id":"a","title":{"en":"A"},"action":{"type":"page","page":"pick"}}]}"""
        val zip = validZip(
            "panels/pick.json" to validSchema.toByteArray(),
            "scripts/pick.sh" to "#!/bin/sh\n".toByteArray(),
            "pages/main.json" to page.toByteArray(),
            "scripts/main.sh" to "#!/bin/sh\n".toByteArray(),
        )

        val result = PluginPackages.inspect(zip, parseAs(testManifest(contributions = contributions)))

        assertTrue(result is PackageResult.Success)
    }

    @Test
    fun referencedFilesCoverPagesAndNewScriptKinds() {
        val contributions = PluginContributions(
            pages = listOf(
                PageContribution(
                    "main",
                    LocalizedText(mapOf("en" to "Main")),
                    "pages/main.json",
                    "scripts/main.sh",
                ),
            ),
            extraKeyAdditions = listOf(
                ExtraKeyAdditionContribution(
                    "ops",
                    LocalizedText(mapOf("en" to "Ops")),
                    listOf(ExtraKeySpec.Script("scripts/op.sh", null, null)),
                ),
            ),
            mcpTools = listOf(
                McpToolContribution(
                    "check",
                    "check_mirror",
                    LocalizedText(mapOf("en" to "Check")),
                    """{"type":"object"}""",
                    "scripts/mcp.sh",
                    McpToolPermission.Read,
                ),
            ),
        )
        val entries = listOf<Pair<String, ByteArray?>>(
            "pages/main.json" to validPage.toByteArray(),
            "scripts/main.sh" to "#!/bin/sh\n".toByteArray(),
            "scripts/op.sh" to "#!/bin/sh\n".toByteArray(),
            "scripts/mcp.sh" to "#!/bin/sh\n".toByteArray(),
        )
        fun zipWithout(missing: String) = validZip(
            *entries.filter { it.first != missing }.toTypedArray(),
        )

        // Every referenced file must ship in the package.
        for ((path, _) in entries) {
            val result = PluginPackages.inspect(zipWithout(path), parseAs(testManifest(contributions = contributions)))
            assertEquals(PackageResult.MissingFile(path), result)
        }
        val complete = PluginPackages.inspect(
            validZip(*entries.toTypedArray()),
            parseAs(testManifest(contributions = contributions)),
        )
        assertTrue(complete is PackageResult.Success)
    }

    @Test
    fun scriptSourcedDataFilesNeedTheirScriptNotADataFile() {
        val contributions = PluginContributions(
            colorSchemes = listOf(
                ColorSchemeContribution("auto", LocalizedText(mapOf("en" to "Auto")), null, "scripts/scheme.sh"),
            ),
        )
        val zip = validZip("scripts/scheme.sh" to "#!/bin/sh\n".toByteArray())

        val result = PluginPackages.inspect(zip, parseAs(testManifest(contributions = contributions)))

        // No static file to validate: the script generates the scheme per environment.
        assertTrue(result is PackageResult.Success)
    }

    // endregion

    @Test
    fun installExtractsVersionAndSetsCurrent() {
        val pluginsRoot = newPluginsRoot()
        val zip = validZip("scripts/switch.sh" to "#!/bin/sh\n".toByteArray())

        val result = PluginPackages.install(zip, pluginsRoot, parseAs(testManifest()))

        assertTrue(result is PackageResult.Success)
        val pluginDir = File(pluginsRoot, "dev.example.test")
        assertEquals("1.0.0", File(pluginDir, "current").readText())
        assertFalse(File(pluginDir, "previous").exists())
        assertEquals("#!/bin/sh\n", File(pluginDir, "1.0.0/scripts/switch.sh").readText())
        assertFalse(File(pluginDir, ".staging-1.0.0").exists())
    }

    @Test
    fun installRejectsInvalidPackage() {
        val pluginsRoot = newPluginsRoot()
        val zip = newZip("scripts/x.sh" to "x".toByteArray())

        val result = PluginPackages.install(zip, pluginsRoot, parseAs(testManifest()))

        assertEquals(PackageResult.MissingManifest, result)
        assertFalse(File(pluginsRoot, "dev.example.test").exists())
    }

    @Test
    fun installFailureLeavesNoStaging() {
        val pluginsRoot = newPluginsRoot()
        // "conflict" is a file, so "conflict/inner.txt" cannot be written after it.
        val zip = newZip(
            "plugin.json" to manifestJson.toByteArray(),
            "conflict" to "file".toByteArray(),
            "conflict/inner.txt" to "inner".toByteArray(),
        )

        val result = PluginPackages.install(zip, pluginsRoot, parseAs(testManifest()))

        assertTrue(result is PackageResult.IoError)
        val pluginDir = File(pluginsRoot, "dev.example.test")
        assertFalse(pluginDir.exists())
        assertTrue(pluginsRoot.walkTopDown().none { it.name.startsWith(".staging-") })
    }

    @Test
    fun commitKeepsOnlyCurrentVersion() {
        val pluginsRoot = newPluginsRoot()
        installVersion(pluginsRoot, "1.0.0")
        installVersion(pluginsRoot, "2.0.0")
        val pluginDir = File(pluginsRoot, "dev.example.test")
        assertEquals("1.0.0", File(pluginDir, "previous").readText())

        assertTrue(PluginPackages.commit(pluginsRoot, "dev.example.test"))

        assertTrue(File(pluginDir, "2.0.0").isDirectory)
        assertFalse(File(pluginDir, "1.0.0").exists())
        assertFalse(File(pluginDir, "previous").exists())
        assertEquals("2.0.0", File(pluginDir, "current").readText())
    }

    @Test
    fun rollbackPointsBackToPreviousVersion() {
        val pluginsRoot = newPluginsRoot()
        installVersion(pluginsRoot, "1.0.0")
        installVersion(pluginsRoot, "2.0.0")
        val pluginDir = File(pluginsRoot, "dev.example.test")

        assertTrue(PluginPackages.rollback(pluginsRoot, "dev.example.test"))

        assertEquals("1.0.0", File(pluginDir, "current").readText())
        assertFalse(File(pluginDir, "previous").exists())
        // The failed version is removed like commit would, leaving no orphan directory.
        assertFalse(File(pluginDir, "2.0.0").exists())
        assertTrue(File(pluginDir, "1.0.0").isDirectory)

        assertTrue(PluginPackages.commit(pluginsRoot, "dev.example.test"))
        assertTrue(File(pluginDir, "1.0.0").isDirectory)
        assertFalse(File(pluginDir, "2.0.0").exists())
    }

    @Test
    fun rollbackWithoutPreviousVersionFails() {
        val pluginsRoot = newPluginsRoot()
        installVersion(pluginsRoot, "1.0.0")

        assertFalse(PluginPackages.rollback(pluginsRoot, "dev.example.test"))
        assertFalse(PluginPackages.commit(pluginsRoot, "missing.plugin"))
    }

    @Test
    fun uninstallRemovesPluginAndData() {
        val pluginsRoot = newPluginsRoot()
        val dataRoot = newPluginsRoot("data")
        installVersion(pluginsRoot, "1.0.0")
        val dataDir = File(dataRoot, "dev.example.test")
        File(dataDir, "state").mkdirs()
        File(dataDir, "state/mine.txt").writeText("kept")

        assertTrue(PluginPackages.uninstall(pluginsRoot, "dev.example.test", dataRoot))

        assertFalse(File(pluginsRoot, "dev.example.test").exists())
        assertFalse(dataDir.exists())
    }

    @Test
    fun uninstallRemovesSealedPluginTree() {
        assumeTrue(
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
        )
        val pluginsRoot = newPluginsRoot()
        val dataRoot = newPluginsRoot("data")
        installVersion(pluginsRoot, "1.0.0")
        // Installed plugins lose their write bits; uninstall must still remove them.
        PluginIntegrity.seal(File(pluginsRoot, "dev.example.test/1.0.0"))

        assertTrue(PluginPackages.uninstall(pluginsRoot, "dev.example.test", dataRoot))

        assertFalse(File(pluginsRoot, "dev.example.test").exists())
    }

    @Test
    fun uninstallReportsFailureAndKeepsData() {
        assumeTrue(
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
        )
        val pluginsRoot = newPluginsRoot()
        val dataRoot = newPluginsRoot("data")
        installVersion(pluginsRoot, "1.0.0")
        val pluginDir = File(pluginsRoot, "dev.example.test")
        val dataDir = File(dataRoot, "dev.example.test")
        File(dataDir, "state").mkdirs()

        // The package layer restores owner bits inside the tree on the way down, so the
        // only honest block left is the parent: without its write bit the package
        // directory itself cannot be unlinked.
        Files.setPosixFilePermissions(
            pluginsRoot.toPath(), PosixFilePermissions.fromString("r-xr-xr-x"),
        )
        val removed = try {
            PluginPackages.uninstall(pluginsRoot, "dev.example.test", dataRoot)
        } finally {
            Files.setPosixFilePermissions(
                pluginsRoot.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"),
            )
        }

        assertFalse(removed)
        assertTrue(pluginDir.isDirectory)
        // The data directory survives with the plugin so a retry removes both together.
        assertTrue(dataDir.isDirectory)
    }

    @Test
    fun commitRejectsACorruptPointer() {
        val pluginsRoot = newPluginsRoot()
        installVersion(pluginsRoot, "1.0.0")
        installVersion(pluginsRoot, "2.0.0")
        val pluginDir = File(pluginsRoot, "dev.example.test")
        // An emptied or garbage pointer must never be treated as a directory name.
        File(pluginDir, "current").writeText("")

        assertFalse(PluginPackages.commit(pluginsRoot, "dev.example.test"))

        assertTrue(File(pluginDir, "1.0.0").isDirectory)
        assertTrue(File(pluginDir, "2.0.0").isDirectory)
    }

    @Test
    fun sameVersionReinstallKeepsCurrentValid() {
        val pluginsRoot = newPluginsRoot()
        installVersion(pluginsRoot, "1.0.0")
        val pluginDir = File(pluginsRoot, "dev.example.test")
        File(pluginDir, "1.0.0/marker.txt").writeText("old")

        // Reinstalling the installed version replaces its files without a missing-current window.
        val zip = validZip("marker.txt" to "new".toByteArray())
        assertTrue(PluginPackages.install(zip, pluginsRoot, parseAs(testManifest())) is PackageResult.Success)

        assertEquals("1.0.0", File(pluginDir, "current").readText())
        assertEquals("new", File(pluginDir, "1.0.0/marker.txt").readText())
        assertFalse(File(pluginDir, "previous").exists())
        assertTrue(pluginsRoot.walkTopDown().none { it.name.startsWith(".staging-") || it.name.startsWith(".replaced-") })
    }

    @Test
    fun pruneRemovesDirectoriesNoPointerReferences() {
        val pluginsRoot = newPluginsRoot()
        val dataRoot = newPluginsRoot("data")
        installVersion(pluginsRoot, "1.0.0")
        installVersion(pluginsRoot, "2.0.0")
        val pluginDir = File(pluginsRoot, "dev.example.test")
        // Leftovers an interrupted install or rollback can leave behind.
        File(pluginDir, ".staging-3.0.0").mkdirs()
        File(pluginDir, ".replaced-9.9.9").mkdirs()
        File(pluginDir, "3.0.0").mkdirs()
        File(pluginDir, "stray.txt").writeText("x")
        File(dataRoot, "dev.example.test").mkdirs()
        File(dataRoot, "dev.example.gone").mkdirs()

        PluginPackages.prune(pluginsRoot, dataRoot)

        assertTrue(File(pluginDir, "current").isFile)
        assertTrue(File(pluginDir, "previous").isFile)
        assertEquals(
            setOf("current", "previous", "1.0.0", "2.0.0"),
            pluginDir.list()?.toSet(),
        )
        assertTrue(File(dataRoot, "dev.example.test").isDirectory)
        assertFalse(File(dataRoot, "dev.example.gone").exists())
    }

    @Test
    fun pruneFinishesAnInterruptedSameVersionReinstall() {
        val pluginsRoot = newPluginsRoot()
        installVersion(pluginsRoot, "1.0.0")
        val pluginDir = File(pluginsRoot, "dev.example.test")
        // current names a missing directory; the fresh copy waits in staging.
        File(pluginDir, "1.0.0").deleteRecursively()
        File(pluginDir, ".staging-1.0.0/plugin.json").apply { parentFile.mkdirs() }.writeText(manifestJson)

        PluginPackages.prune(pluginsRoot, dataRoot = File(temporaryFolder.root, "unused-data"))

        assertTrue(File(pluginDir, "1.0.0/plugin.json").isFile)
        assertEquals(setOf("current", "1.0.0"), pluginDir.list()?.toSet())
    }

    @Test
    fun installPreservesUnixExecuteBits() {
        org.junit.Assume.assumeTrue(
            java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
        )
        val pluginsRoot = newPluginsRoot()
        val zip = validZip("scripts/run.sh" to "#!/bin/sh\n".toByteArray())
        markCentralEntryMode(zip, "scripts/run.sh", 0x81ED)

        val result = PluginPackages.install(zip, pluginsRoot, parseAs(testManifest()))

        assertTrue(result is PackageResult.Success)
        val script = File(pluginsRoot, "dev.example.test/1.0.0/scripts/run.sh")
        assertTrue(script.canExecute())
    }

    @Test
    fun inspectRejectsOversizedCentralDirectoryBeforeReading() {
        // The EOCD record claims far more entries than exist; the pre-check must reject the
        // archive before ZipFile ever loads its central directory.
        val zip = validZip("extra.txt" to "x".toByteArray())
        patchEndOfCentralDirectory(zip) { bytes, eocd ->
            // Total entries field (offset 10): far above the 2000-entry cap.
            bytes[eocd + 10] = 0xD1.toByte()
            bytes[eocd + 11] = 0x07
        }

        val result = PluginPackages.inspect(zip, parseAs(testManifest()))

        val failure = result as PackageResult.TooManyEntries
        assertEquals(2001, failure.count)
    }

    /** Rewrites [entryName]'s central-directory record so its Unix mode becomes [mode]. */
    private fun markCentralEntryMode(zip: File, entryName: String, mode: Int) {
        val bytes = zip.readBytes()
        val eocd = bytes.size - 22
        fun u16(at: Int) = (bytes[at].toInt() and 0xFF) or
            ((bytes[at + 1].toInt() and 0xFF) shl 8)
        fun u32(at: Int) = (bytes[at].toLong() and 0xFF) or
            ((bytes[at + 1].toLong() and 0xFF) shl 8) or
            ((bytes[at + 2].toLong() and 0xFF) shl 16) or
            ((bytes[at + 3].toLong() and 0xFF) shl 24)
        var position = u32(eocd + 16).toInt()
        val end = position + u32(eocd + 12).toInt()
        while (position < end) {
            val nameLength = u16(position + 28)
            val nameStart = position + 46
            if (String(bytes, nameStart, nameLength, Charsets.UTF_8) == entryName) {
                // version made by: Unix host; external attributes: mode << 16, little-endian
                bytes[position + 4] = 0x14
                bytes[position + 5] = 0x03
                bytes[position + 38] = 0x00
                bytes[position + 39] = 0x00
                bytes[position + 40] = (mode and 0xFF).toByte()
                bytes[position + 41] = ((mode ushr 8) and 0xFF).toByte()
                zip.writeBytes(bytes)
                return
            }
            position = nameStart + nameLength + u16(position + 30) + u16(position + 32)
        }
        error("no central directory record for $entryName")
    }

    /** Applies [block] to the end-of-central-directory record at the end of [zip]. */
    private fun patchEndOfCentralDirectory(zip: File, block: (ByteArray, Int) -> Unit) {
        val bytes = zip.readBytes()
        block(bytes, bytes.size - 22)
        zip.writeBytes(bytes)
    }

    @Test
    fun sha256MatchesKnownVector() {
        val file = File(temporaryFolder.root, "empty.bin")
        file.writeBytes(ByteArray(0))

        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            PluginPackages.sha256(file),
        )
    }

    @Test
    fun packDirectoryProducesAPackageThatInspectionAccepts() {
        val folder = File(temporaryFolder.root, "folder-plugin").apply { mkdirs() }
        File(folder, "plugin.json").writeText(manifestJson)
        File(folder, "scripts").mkdirs()
        File(folder, "scripts/run.sh").writeText("echo hi\n")
        val zip = File(temporaryFolder.root, "packed.ztplugin")

        assertEquals(null, PluginPackages.packDirectory(folder, zip))

        val inspected = PluginPackages.inspect(zip, parseAs(testManifest()))
        assertTrue(inspected is PackageResult.Success)
    }

    @Test
    fun packDirectoryRefusesSymbolicLinks() {
        val folder = File(temporaryFolder.root, "linked-plugin").apply { mkdirs() }
        File(folder, "plugin.json").writeText(manifestJson)
        val target = File(temporaryFolder.root, "outside.txt").apply { writeText("secret") }
        val link = folder.toPath().resolve("leak.txt")
        assumeTrue(runCatching { Files.createSymbolicLink(link, target.toPath()) }.isSuccess)

        val result = PluginPackages.packDirectory(folder, File(temporaryFolder.root, "linked.ztplugin"))

        assertEquals(PackageResult.SymbolicLink("leak.txt"), result)
    }
}
