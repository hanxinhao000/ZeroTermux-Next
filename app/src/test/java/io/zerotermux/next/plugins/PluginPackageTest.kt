package io.zerotermux.next.plugins

import io.zerotermux.next.plugins.data.PluginPackages
import io.zerotermux.next.plugins.data.PluginPackages.PackageResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class PluginPackageTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private var zipCounter = 0

    private val manifestJson = """{"schema":1,"id":"dev.example.test","version":"1.0.0"}"""

    private fun testManifest(
        id: String = "dev.example.test",
        version: String = "1.0.0",
        contributions: PluginContributions = PluginContributions(),
    ): PluginManifest = PluginManifest(
        id = id,
        version = version,
        minAppVersion = 1,
        name = LocalizedText("Test", null),
        summary = LocalizedText("Test plugin", null),
        description = LocalizedText("A test plugin", null),
        developer = "Tester",
        license = "MIT",
        sourceUrl = "https://example.com/test",
        environments = null,
        capabilities = emptySet(),
        contributions = contributions,
    )

    private fun parseAs(manifest: PluginManifest): (String) -> PluginManifest? = { manifest }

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
        val result = PluginPackages.install(zip, pluginsRoot) { testManifest(version = version) }
        assertTrue("install $version failed: $result", result is PackageResult.Success)
    }

    @Test
    fun inspectAcceptsValidPackage() {
        val contributions = PluginContributions(
            colorSchemes = listOf(
                ColorSchemeContribution("dark", LocalizedText("Dark", null), "colors/dark.json"),
            ),
            terminalActions = listOf(
                TerminalActionContribution(
                    id = "switch",
                    title = LocalizedText("Switch", null),
                    script = "scripts/switch.sh",
                    panel = null,
                ),
            ),
        )
        val manifest = testManifest(contributions = contributions)
        val zip = validZip(
            "colors/dark.json" to "{}".toByteArray(),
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
            testManifest()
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

        val result = PluginPackages.inspect(zip) { null }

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
                InfoRowContribution("last", LocalizedText("Last", null), "scripts/last.sh"),
            ),
            runtimes = listOf(
                RuntimeContribution(
                    id = "qemu",
                    name = LocalizedText("QEMU", null),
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
        assertFalse(File(pluginDir, "1.0.0.staging").exists())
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
        assertTrue(pluginsRoot.walkTopDown().none { it.name.endsWith(".staging") })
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
        assertTrue(File(pluginDir, "2.0.0").isDirectory)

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

        PluginPackages.uninstall(pluginsRoot, "dev.example.test", dataRoot)

        assertFalse(File(pluginsRoot, "dev.example.test").exists())
        assertFalse(dataDir.exists())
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
}
