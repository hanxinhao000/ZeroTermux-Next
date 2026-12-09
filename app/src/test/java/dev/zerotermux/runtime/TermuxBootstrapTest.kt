package dev.zerotermux.runtime

import dev.zerotermux.runtime.data.TermuxBootstrap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class TermuxBootstrapTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private var zipCounter = 0

    private fun newZip(vararg entries: Pair<String, String?>): File {
        val file = File(temporaryFolder.root, "bootstrap-${zipCounter++}.zip")
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((name, content) in entries) {
                zip.putNextEntry(ZipEntry(name))
                if (content != null) zip.write(content.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return file
    }

    private fun newPaths(name: String): Pair<File, File> =
        File(temporaryFolder.root, "$name-prefix") to File(temporaryFolder.root, "$name-staging")

    private fun archive(sha256: String) = TermuxBootstrap.Archive(
        url = "https://example.com/bootstrap-aarch64.zip",
        sha256 = sha256,
    )

    private fun assumePosix() {
        assumeTrue(
            "POSIX file attributes are required for symlinks and permissions",
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
        )
    }

    @Test
    fun installExtractsPrefixWithLinksAndPermissions() {
        assumePosix()
        val zip = newZip(
            "SYMLINKS.txt" to "../libexec/real\u2190bin/real\n",
            "bin/tool" to "#!/bin/sh\necho ok\n",
            "lib/x.so" to "elf",
            "libexec/real" to "real",
            "lib/apt/apt-helper" to "helper",
            "lib/apt/methods/http" to "method",
            TermuxBootstrap.SECOND_STAGE_SCRIPT to "#!/bin/sh\n",
        )
        val (prefix, staging) = newPaths("ok")

        val result = TermuxBootstrap.install(zip, prefix, staging)

        assertEquals(TermuxBootstrap.Result.Success, result)
        assertTrue(prefix.isDirectory)
        assertFalse(staging.exists())
        assertFalse(File(prefix, "SYMLINKS.txt").exists())
        assertEquals("#!/bin/sh\necho ok\n", File(prefix, "bin/tool").readText())

        val link = File(prefix, "bin/real").toPath()
        assertTrue(Files.isSymbolicLink(link))
        assertEquals("../libexec/real", Files.readSymbolicLink(link).toString())

        val executable = PosixFilePermissions.fromString("rwx------")
        listOf("bin/tool", "libexec/real", "lib/apt/apt-helper", "lib/apt/methods/http").forEach { name ->
            assertEquals(name, executable, Files.getPosixFilePermissions(File(prefix, name).toPath()))
        }
        assertFalse(
            "lib/x.so should not be executable",
            Files.getPosixFilePermissions(File(prefix, "lib/x.so").toPath())
                .contains(PosixFilePermission.OWNER_EXECUTE),
        )
        assertTrue(File(prefix, TermuxBootstrap.SECOND_STAGE_SCRIPT).isFile)
    }

    @Test
    fun installRejectsEntryEscapingStaging() {
        assumePosix()
        val zip = newZip(
            "../evil.txt" to "x",
            "bin/tool" to "ok",
            "SYMLINKS.txt" to "a\u2190b\n",
        )
        val (prefix, staging) = newPaths("dotdot")

        val result = TermuxBootstrap.install(zip, prefix, staging)

        val failure = result as TermuxBootstrap.Result.UnsafePath
        assertEquals("../evil.txt", failure.path)
        assertFalse(staging.exists())
        assertFalse(prefix.exists())
    }

    @Test
    fun installRejectsAbsoluteEntryPath() {
        assumePosix()
        val zip = newZip(
            "/tmp/evil.txt" to "x",
            "SYMLINKS.txt" to "a\u2190b\n",
        )
        val (prefix, staging) = newPaths("absolute")

        val result = TermuxBootstrap.install(zip, prefix, staging)

        assertTrue(result is TermuxBootstrap.Result.UnsafePath)
        assertFalse(staging.exists())
        assertFalse(prefix.exists())
    }

    @Test
    fun installRejectsSymlinkPathEscapingStaging() {
        assumePosix()
        val zip = newZip(
            "SYMLINKS.txt" to "target\u2190../escape\n",
            "target" to "x",
        )
        val (prefix, staging) = newPaths("linkdotdot")

        val result = TermuxBootstrap.install(zip, prefix, staging)

        val failure = result as TermuxBootstrap.Result.UnsafePath
        assertEquals("../escape", failure.path)
        assertFalse(staging.exists())
        assertFalse(prefix.exists())
    }

    @Test
    fun installRejectsLinkNestedUnderAnotherLink() {
        assumePosix()
        val zip = newZip(
            "SYMLINKS.txt" to "t1\u2190a\nt2\u2190a/b\n",
            "t1" to "1",
            "t2" to "2",
        )
        val (prefix, staging) = newPaths("nested")

        val result = TermuxBootstrap.install(zip, prefix, staging)

        val failure = result as TermuxBootstrap.Result.UnsafePath
        assertEquals("a/b", failure.path)
        assertFalse(staging.exists())
        assertFalse(prefix.exists())
    }

    @Test
    fun installRejectsArchiveWithoutSymlinks() {
        assumePosix()
        val zip = newZip("bin/tool" to "x")
        val (prefix, staging) = newPaths("nosymlinks")

        val result = TermuxBootstrap.install(zip, prefix, staging)

        assertTrue(result is TermuxBootstrap.Result.MalformedArchive)
        assertFalse(staging.exists())
        assertFalse(prefix.exists())
    }

    @Test
    fun installRejectsMalformedSymlinksFile() {
        assumePosix()
        val zip = newZip(
            "SYMLINKS.txt" to "no separator on this line\n",
            "bin/tool" to "x",
        )
        val (prefix, staging) = newPaths("badsym")

        val result = TermuxBootstrap.install(zip, prefix, staging)

        assertTrue(result is TermuxBootstrap.Result.MalformedArchive)
        assertFalse(staging.exists())
        assertFalse(prefix.exists())
    }

    @Test
    fun installRejectsExistingPrefix() {
        assumePosix()
        val zip = newZip(
            "SYMLINKS.txt" to "a\u2190b\n",
            "a" to "1",
        )
        val (prefix, staging) = newPaths("exists")
        assertTrue(prefix.mkdirs())

        val result = TermuxBootstrap.install(zip, prefix, staging)

        assertTrue(result is TermuxBootstrap.Result.IoError)
        assertFalse(staging.exists())
    }

    @Test
    fun installRejectsNonZipFile() {
        assumePosix()
        val zip = File(temporaryFolder.root, "not-a-zip.bin")
        zip.writeText("this is not a zip")
        val (prefix, staging) = newPaths("notzip")

        val result = TermuxBootstrap.install(zip, prefix, staging)

        assertTrue(result is TermuxBootstrap.Result.MalformedArchive)
        assertFalse(staging.exists())
        assertFalse(prefix.exists())
    }

    @Test
    fun verifyRejectsChecksumMismatch() {
        val file = File(temporaryFolder.root, "corrupted.zip")
        file.writeText("download corrupted")
        val pinned = archive("a".repeat(64))

        val result = TermuxBootstrap.verify(file, pinned)

        val failure = result as TermuxBootstrap.Result.ChecksumMismatch
        assertEquals(pinned.sha256, failure.expected)
        assertEquals(TermuxBootstrap.sha256Hex(file), failure.actual)
    }

    @Test
    fun verifyReportsIoErrorForMissingFile() {
        val result = TermuxBootstrap.verify(
            File(temporaryFolder.root, "missing.zip"),
            archive("b".repeat(64)),
        )

        assertTrue(result is TermuxBootstrap.Result.IoError)
    }

    @Test
    fun sha256HexMatchesKnownVector() {
        val file = File(temporaryFolder.root, "empty.bin")
        file.writeBytes(ByteArray(0))

        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            TermuxBootstrap.sha256Hex(file),
        )
    }

    @Test
    fun requiredSpaceSumsUncompressedEntrySizes() {
        val big = "x".repeat(1000)
        val zip = newZip(
            "SYMLINKS.txt" to "a\u2190b\n",
            "a" to "1",
            "dir/" to null,
            "big.bin" to big,
        )

        val expected = "a\u2190b\n".toByteArray().size + 1 + big.toByteArray().size
        assertEquals(expected.toLong(), TermuxBootstrap.requiredSpace(zip))
    }

    @Test
    fun requiredSpaceReturnsNullForNonZip() {
        val file = File(temporaryFolder.root, "text.txt")
        file.writeText("hello")

        assertNull(TermuxBootstrap.requiredSpace(file))
    }

    @Test
    fun parseReleaseReadsVersionAndArchive() {
        val json = """
            {
              "name": "termux-bootstrap",
              "version": "bootstrap-2099.01.01-r1",
              "files": {
                "aarch64": {"url": "https://example.com/a.zip", "sha256": "${"a".repeat(64)}"}
              },
              "notes": "fields the app does not read are ignored"
            }
        """.trimIndent()

        val release = TermuxBootstrap.parseRelease(json)

        assertEquals("bootstrap-2099.01.01-r1", release?.version)
        assertEquals("https://example.com/a.zip", release?.archive?.url)
        assertEquals("a".repeat(64), release?.archive?.sha256)
    }

    @Test
    fun parseReleaseReadsTheCheckedInRegistry() {
        // Gradle runs tests with the module dir as working directory; an IDE may use
        // the repository root, so both are tried.
        val file = listOf(
            File("../upstream/termux-bootstrap.json"),
            File("upstream/termux-bootstrap.json"),
        ).firstOrNull { it.isFile }
            ?: throw AssertionError("upstream/termux-bootstrap.json not found")

        val release = TermuxBootstrap.parseRelease(file.readText())

        assertNotNull(release)
        assertTrue(release?.archive?.url?.endsWith("bootstrap-aarch64.zip") == true)
    }

    @Test
    fun parseReleaseRejectsMalformedJson() {
        assertNull(TermuxBootstrap.parseRelease("{not json"))
        assertNull(TermuxBootstrap.parseRelease(""))
        assertNull(TermuxBootstrap.parseRelease("[1, 2]"))
    }

    @Test
    fun parseReleaseRejectsMissingOrBadFields() {
        val noFiles = """{"version": "v1"}"""
        val emptyFiles = """{"version": "v1", "files": {}}"""
        val badSha = """
            {"version": "v1", "files": {"aarch64": {"url": "u", "sha256": "xyz"}}}
        """.trimIndent()
        val noUrl = """
            {"version": "v1", "files": {"aarch64": {"sha256": "${"a".repeat(64)}"}}}
        """.trimIndent()
        val twoAbis = """
            {"version": "v1", "files": {
              "aarch64": {"url": "u", "sha256": "${"a".repeat(64)}"},
              "x86_64": {"url": "u", "sha256": "${"b".repeat(64)}"}
            }}
        """.trimIndent()

        assertNull(TermuxBootstrap.parseRelease(noFiles))
        assertNull(TermuxBootstrap.parseRelease(emptyFiles))
        assertNull(TermuxBootstrap.parseRelease(badSha))
        assertNull(TermuxBootstrap.parseRelease(noUrl))
        assertNull(TermuxBootstrap.parseRelease(twoAbis))
    }
}
