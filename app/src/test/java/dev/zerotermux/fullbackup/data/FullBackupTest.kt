package dev.zerotermux.fullbackup.data

import dev.zerotermux.fullbackup.FullBackupEntry
import dev.zerotermux.fullbackup.FullBackupEntryType
import dev.zerotermux.fullbackup.FullBackupException
import dev.zerotermux.fullbackup.FullBackupFailure
import dev.zerotermux.fullbackup.FullBackupFormat
import dev.zerotermux.fullbackup.FullBackupPaths
import dev.zerotermux.fullbackup.FullBackupTrailer
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.time.Instant
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Full package round trips and refusals: content, modes, times, links and long names survive;
 * a wrong passphrase, cut or edited bytes, an unknown or newer package, and unsafe entries are
 * each refused with their own failure kind.
 */
class FullBackupTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val writer = FullBackupWriter(appVersion = "1.1.1", clock = { Instant.parse("2026-12-20T00:00:00Z") })
    private val reader = FullBackupReader(currentAppVersion = "1.1.1")
    private val passphrase = "correct horse 密码"

    @Test
    fun `a tree round-trips with content, modes, times, links and a long name`() {
        val big =ByteArray(3 * FullBackupFormat.CHUNK_BYTES + 12_345) { (it * 31 % 251).toByte() }
        val longName = "d".repeat(60) + "/" + "e".repeat(60) + "/" + "f".repeat(60) + ".txt"
        val entries = listOf(
            directory("a", mode = 0x1ED, mtime = 1_700_000_000),
            directory("a/b", mode = 0x1C0, mtime = 1_700_000_100),
            file("a/b/small.txt", "hello\n".toByteArray(), mode = 0x1A4, mtime = 1_700_000_200),
            file("a/b/empty", ByteArray(0), mode = 0x180, mtime = 1_700_000_300),
            file("big.bin", big, mode = 0x180, mtime = 1_700_000_400),
            file(longName, "long".toByteArray(), mode = 0x1A4, mtime = 1_700_000_500),
            symlink("link", "a/b/small.txt", mtime = 1_700_000_600),
        )
        val package_ = pack(entries)

        val staging = temp.newFolder("restore").toPath()
        val summary = reader.restore(ByteArrayInputStream(package_), passphrase, staging, HostTreeAttributes)
        assertEquals(entries.size, summary.entries)
        assertEquals(staging.resolve("a/b/small.txt").toFile().length(), 6L)

        assertEquals(entries.size, summary.entries)
        assertEquals("1.1.1", summary.header.appVersion)
        assertArrayEquals("hello\n".toByteArray(), Files.readAllBytes(staging.resolve("a/b/small.txt")))
        assertArrayEquals(big, Files.readAllBytes(staging.resolve("big.bin")))
        assertEquals(0L, Files.size(staging.resolve("a/b/empty")))
        assertArrayEquals("long".toByteArray(), Files.readAllBytes(staging.resolve(longName)))
        assertEquals("a/b/small.txt", Files.readSymbolicLink(staging.resolve("link")).toString())
        assertEquals(permissions(0x1A4), Files.getPosixFilePermissions(staging.resolve("a/b/small.txt")))
        assertEquals(permissions(0x1C0), Files.getPosixFilePermissions(staging.resolve("a/b")))
        assertEquals(1_700_000_200L, Files.getLastModifiedTime(staging.resolve("a/b/small.txt")).toMillis() / 1000)
        assertEquals(1_700_000_100L, Files.getLastModifiedTime(staging.resolve("a/b")).toMillis() / 1000)
        assertTrue(Files.isDirectory(staging.resolve("a")))
        assertFalse(Files.isSymbolicLink(staging.resolve("a/b")))
        assertEquals(writeSummary(entries).plainBytes, summary.plainBytes)
        // The link's own time, not its target's, comes back.
        assertEquals(
            1_700_000_600L,
            Files.getLastModifiedTime(staging.resolve("link"), java.nio.file.LinkOption.NOFOLLOW_LINKS).toMillis() / 1000,
        )
    }

    @Test
    fun `sticky and setgid bits come back as the package recorded them`() {
        // A rootfs's /tmp is 1777 and a cache directory is 2771; the whole mode is restored, not the nine bits.
        val entries = listOf(
            directory("tmp", mode = 0x3FF, mtime = 1_700_000_000),
            directory("cache", mode = 0x1F9 or 0x400, mtime = 1_700_000_000),
            directory("both", mode = 0x1C0 or 0x600, mtime = 1_700_000_000),
        )
        val staging = temp.newFolder("special").toPath()
        reader.restore(ByteArrayInputStream(pack(entries)), passphrase, staging, HostTreeAttributes)
        fun mode(path: String) = Files.getAttribute(staging.resolve(path), "unix:mode") as Int and 0xFFF
        assertEquals("1777", Integer.toOctalString(mode("tmp")))
        assertEquals("2771", Integer.toOctalString(mode("cache")))
        assertEquals("3700", Integer.toOctalString(mode("both")))
    }

    @Test
    fun `a directory without special bits is restored without them`() {
        val staging = temp.newFolder("plain-mode").toPath()
        reader.restore(ByteArrayInputStream(pack(listOf(directory("d", mode = 0x1ED, mtime = 1_700_000_000)))), passphrase, staging, HostTreeAttributes)
        assertEquals("755", Integer.toOctalString(Files.getAttribute(staging.resolve("d"), "unix:mode") as Int and 0xFFF))
    }

    @Test
    fun `an empty package and a file of exactly one chunk round-trip`() {
        val empty = pack(emptyList())
        val staging = temp.newFolder("empty").toPath()
        assertEquals(0, reader.restore(ByteArrayInputStream(empty), passphrase, staging, HostTreeAttributes).entries)

        val exact = ByteArray(FullBackupFormat.CHUNK_BYTES) { 7 }
        val staging2 = temp.newFolder("exact").toPath()
        reader.restore(ByteArrayInputStream(pack(listOf(file("one", exact)))), passphrase, staging2, HostTreeAttributes)
        assertArrayEquals(exact, Files.readAllBytes(staging2.resolve("one")))
    }

    @Test
    fun `a wrong passphrase is refused as wrong passphrase`() {
        val package_ = pack(listOf(file("x", "data".toByteArray())))
        expectFailure(FullBackupFailure.WrongPassphrase) {
            reader.restore(ByteArrayInputStream(package_), "not the passphrase", temp.newFolder("w").toPath(), HostTreeAttributes)
        }
    }

    @Test
    fun `an edited byte in a later chunk is damage, not a passphrase problem`() {
        val package_ = pack(listOf(file("big", ByteArray(2 * FullBackupFormat.CHUNK_BYTES + 5) { 1 })))
        val prefixEnd = prefixLength(package_)
        val firstChunkLength = ByteBuffer.wrap(package_, prefixEnd, 4).int
        val secondChunkBody = prefixEnd + 5 + firstChunkLength + 5 + 100
        val tampered = package_.copyOf().also { it[secondChunkBody] = (it[secondChunkBody].toInt() xor 0x55).toByte() }
        expectFailure(FullBackupFailure.Damaged) {
            reader.restore(ByteArrayInputStream(tampered), passphrase, temp.newFolder("t").toPath(), HostTreeAttributes)
        }
    }

    @Test
    fun `an edited header is refused because the chunks are bound to it`() {
        val package_ = pack(listOf(file("x", "data".toByteArray())))
        val headerStart = FullBackupFormat.MAGIC.size + 4
        val tampered = package_.copyOf().also { it[headerStart + 2] = (it[headerStart + 2].toInt() xor 1).toByte() }
        expectFailureAny {
            reader.restore(ByteArrayInputStream(tampered), passphrase, temp.newFolder("h").toPath(), HostTreeAttributes)
        }
    }

    @Test
    fun `a cut package is refused as truncated at every kind of cut`() {
        val package_ = pack(listOf(file("big", ByteArray(2 * FullBackupFormat.CHUNK_BYTES + 5) { 3 })))
        val prefixEnd = prefixLength(package_)
        val firstChunkLength = ByteBuffer.wrap(package_, prefixEnd, 4).int
        val secondChunkStart = prefixEnd + 5 + firstChunkLength
        val cuts = listOf(
            5, // inside the magic
            FullBackupFormat.MAGIC.size + 10, // inside the header JSON
            prefixEnd + 2, // inside the first chunk's length
            prefixEnd + 7, // inside the first chunk's body
            secondChunkStart, // exactly before the second chunk: the final chunk is missing
            package_.size - 3, // inside the last chunk
            package_.size / 2,
        )
        for (cut in cuts) {
            expectFailure(FullBackupFailure.Truncated, "cut at $cut") {
                reader.restore(ByteArrayInputStream(package_.copyOf(cut)), passphrase, temp.newFolder("c$cut").toPath(), HostTreeAttributes)
            }
        }
    }

    @Test
    fun `bytes after the final chunk are refused as damage`() {
        val package_ = pack(listOf(file("x", "data".toByteArray()))) + byteArrayOf(0)
        expectFailure(FullBackupFailure.Damaged) {
            reader.restore(ByteArrayInputStream(package_), passphrase, temp.newFolder("tail").toPath(), HostTreeAttributes)
        }
    }

    @Test
    fun `a file that is not a full package is refused before any passphrase`() {
        expectFailure(FullBackupFailure.NotFullPackage) {
            reader.inspect(ByteArrayInputStream(byteArrayOf(0x1f, 0x8b.toByte(), 8, 0, 0, 0, 0, 0)))
        }
        expectFailure(FullBackupFailure.NotFullPackage) {
            reader.inspect(ByteArrayInputStream("PK\u0003\u0004 a zip from Termux".toByteArray()))
        }
        expectFailure(FullBackupFailure.NotFullPackage) {
            reader.inspect(ByteArrayInputStream(ByteArray(0)))
        }
    }

    @Test
    fun `a package from a newer app is refused with the version it needs`() {
        val newer = FullBackupWriter(appVersion = "9.9.9").let { w ->
            ByteArrayOutputStream().also { w.write(sequenceOf(file("x", "d".toByteArray())), it, passphrase, 1000) }
        }.toByteArray()
        val error = expectFailure(FullBackupFailure.NewerPackage) {
            reader.restore(ByteArrayInputStream(newer), passphrase, temp.newFolder("n").toPath(), HostTreeAttributes)
        }
        assertEquals("9.9.9", error.requiredAppVersion)
    }

    @Test
    fun `a header with a higher schema is refused with the version it names`() {
        val json = """{"format":"zerotermux-full-backup","schema":2,"requiredAppVersion":"2.0.0"}"""
            .toByteArray(Charsets.UTF_8)
        val package_ = FullBackupFormat.MAGIC + byteArrayOf(0, 0, 0, json.size.toByte()) + json
        val error = expectFailure(FullBackupFailure.NewerPackage) {
            reader.inspect(ByteArrayInputStream(package_))
        }
        assertEquals("2.0.0", error.requiredAppVersion)
    }

    @Test
    fun `an older package from a lower version reads normally`() {
        val older = FullBackupWriter(appVersion = "1.0.0").let { w ->
            ByteArrayOutputStream().also { w.write(sequenceOf(file("x", "d".toByteArray())), it, passphrase, 1000) }
        }.toByteArray()
        val header = reader.inspect(ByteArrayInputStream(older))
        assertEquals("1.0.0", header.appVersion)
    }

    @Test
    fun `a trailer that does not match the restored bytes is a checksum mismatch`() {
        val trailer = FullBackupTrailer.encode(sha256 = "abc", entries = 1, bytes = 10)
        expectFailure(FullBackupFailure.ChecksumMismatch) {
            FullBackupTrailer.verify(trailer, actualSha256 = "def", actualEntries = 1, actualBytes = 10)
        }
        expectFailure(FullBackupFailure.ChecksumMismatch) {
            FullBackupTrailer.verify(trailer, actualSha256 = "abc", actualEntries = 2, actualBytes = 10)
        }
        expectFailure(FullBackupFailure.ChecksumMismatch) {
            FullBackupTrailer.verify(trailer, actualSha256 = "abc", actualEntries = 1, actualBytes = 11)
        }
        FullBackupTrailer.verify(trailer, actualSha256 = "abc", actualEntries = 1, actualBytes = 10)
    }

    @Test
    fun `unsafe names are refused by the writer and the path check`() {
        for (bad in listOf("", "/etc/passwd", "../escape", "a/../b", "a//b", "a/./b", "dir/")) {
            expectFailure(FullBackupFailure.UnsafeEntry, bad) { FullBackupPaths.segments(bad) }
        }
        expectFailure(FullBackupFailure.UnsafeEntry) {
            writer.write(sequenceOf(file("../escape", "x".toByteArray())), ByteArrayOutputStream(), passphrase, 1000)
        }
        assertEquals(listOf("a", "b"), FullBackupPaths.segments("a/b"))
    }

    @Test
    fun `an entry that would pass through a symbolic link is refused on restore`() {
        val package_ = pack(
            listOf(
                symlink("escape", "/data/data/dev.zerotermux"),
                file("escape/secret", "x".toByteArray()),
            ),
        )
        expectFailure(FullBackupFailure.UnsafeEntry) {
            reader.restore(ByteArrayInputStream(package_), passphrase, temp.newFolder("sym").toPath(), HostTreeAttributes)
        }
    }

    @Test
    fun `a name listed twice is refused as damage`() {
        val package_ = pack(listOf(file("dup", "1".toByteArray()), file("dup", "2".toByteArray())))
        expectFailure(FullBackupFailure.Damaged) {
            reader.restore(ByteArrayInputStream(package_), passphrase, temp.newFolder("dup").toPath(), HostTreeAttributes)
        }
    }

    @Test
    fun `a file that shrinks during archiving fails instead of writing a short entry`() {
        val shrinking = FullBackupEntry(
            path = "gone",
            type = FullBackupEntryType.File,
            mode = 0x1A4,
            uid = 0,
            gid = 0,
            modifiedSeconds = 1,
            size = 100,
            open = { ByteArrayInputStream(ByteArray(10)) },
        )
        try {
            writer.write(sequenceOf(shrinking), ByteArrayOutputStream(), passphrase, 1000)
            fail("a short file must not produce a package")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("changed"))
        }
    }

    @Test
    fun `an empty passphrase is refused by the writer`() {
        try {
            writer.write(emptySequence(), ByteArrayOutputStream(), "", 1000)
            fail("an empty passphrase must be refused")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message.orEmpty().contains("passphrase"))
        }
    }

    @Test
    fun `versions compare numerically and ignore a release suffix`() {
        assertTrue(FullBackupFormat.compareVersions("1.10.0", "1.9.0") > 0)
        assertEquals(0, FullBackupFormat.compareVersions("1.2", "1.2.0"))
        assertEquals(0, FullBackupFormat.compareVersions("1.1.1-ep.1", "1.1.1"))
        assertTrue(FullBackupFormat.compareVersions("1.0.9", "1.1.0") < 0)
    }

    private fun pack(entries: List<FullBackupEntry>): ByteArray {
        val out = ByteArrayOutputStream()
        writer.write(entries.asSequence(), out, passphrase, iterations = 1000)
        return out.toByteArray()
    }

    private fun writeSummary(entries: List<FullBackupEntry>) =
        writer.write(entries.asSequence(), ByteArrayOutputStream(), passphrase, iterations = 1000)

    private fun prefixLength(package_: ByteArray): Int {
        val length = ByteBuffer.wrap(package_, FullBackupFormat.MAGIC.size, 4).int
        return FullBackupFormat.MAGIC.size + 4 + length
    }

    private fun file(path: String, content: ByteArray, mode: Int = 0x180, mtime: Long = 1_700_000_000): FullBackupEntry =
        FullBackupEntry(
            path = path,
            type = FullBackupEntryType.File,
            mode = mode,
            uid = 0,
            gid = 0,
            modifiedSeconds = mtime,
            size = content.size.toLong(),
            open = { ByteArrayInputStream(content) as InputStream },
        )

    private fun directory(path: String, mode: Int, mtime: Long): FullBackupEntry =
        FullBackupEntry(path, FullBackupEntryType.Directory, mode, 0, 0, mtime)

    private fun symlink(path: String, target: String, mtime: Long = 1_700_000_000): FullBackupEntry =
        FullBackupEntry(path, FullBackupEntryType.Symlink, 0x1FF, 0, 0, mtime, linkTarget = target)

    private fun permissions(mode: Int) =
        PosixFilePermission.values().filterIndexed { i, _ -> mode and (0x100 ushr i) != 0 }.toSet()

    private fun expectFailure(kind: FullBackupFailure, label: String = "", block: () -> Unit): FullBackupException {
        try {
            block()
        } catch (e: FullBackupException) {
            assertEquals("$label: ${e.message}", kind, e.failure)
            return e
        }
        fail("expected $kind $label")
        throw AssertionError("unreachable")
    }

    private fun expectFailureAny(block: () -> Unit) {
        try {
            block()
        } catch (e: FullBackupException) {
            return
        }
        fail("expected a refusal")
    }
}
