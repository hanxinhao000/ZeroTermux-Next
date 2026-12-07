package io.zerotermux.next.environment.data

import io.zerotermux.next.environment.RootfsSource
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.FileSystems
import java.util.zip.GZIPOutputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The unpacker's contract: the declared format picks the subtree, every written path stays
 * inside the staging root, and links that would escape are refused rather than followed.
 */
class RootfsUnpackTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var work: File

    @Before
    fun setUp() {
        work = temporaryFolder.newFolder("work")
    }

    private fun assumePosix() {
        assumeTrue(
            "POSIX file attributes are required for symlinks",
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
        )
    }

    private class Entry(
        val name: String,
        val content: ByteArray? = null,
        val link: String? = null,
        val hardlink: String? = null,
        val dir: Boolean = false,
        val mode: Int = 0b111_101_101,
    )

    private fun tar(entries: List<Entry>, gzip: Boolean = false): File {
        val file = File(temporaryFolder.root, "archive-${System.nanoTime()}.tar${if (gzip) ".gz" else ""}")
        val raw = FileOutputStream(file)
        val out = if (gzip) TarArchiveOutputStream(GZIPOutputStream(raw)) else TarArchiveOutputStream(raw)
        out.use { tar ->
            entries.forEach { e ->
                val entry = when {
                    e.dir -> TarArchiveEntry(e.name, TarConstants.LF_DIR)
                    e.link != null -> TarArchiveEntry(e.name, TarConstants.LF_SYMLINK).apply { linkName = e.link }
                    e.hardlink != null -> TarArchiveEntry(e.name, TarConstants.LF_LINK).apply { linkName = e.hardlink }
                    else -> TarArchiveEntry(e.name).apply { size = e.content!!.size.toLong() }
                }
                entry.mode = e.mode
                tar.putArchiveEntry(entry)
                e.content?.let { tar.write(it) }
                tar.closeArchiveEntry()
            }
        }
        return file
    }

    private fun source(format: String, compression: String = "none") = RootfsSource(
        itemId = "test",
        url = "rootfs/test.tar",
        sha256 = "0".repeat(64),
        size = 0,
        chunkSize = null,
        chunkSha256 = emptyList(),
        format = format,
        compression = compression,
        distribution = "debian",
        release = "trixie",
        installedSize = 0,
    )

    private fun unpack(archive: File, src: RootfsSource = source("rootfs-tar")): Pair<RootfsUnpack.Result, File> {
        val staging = File(work, "staging")
        val result = RootfsUnpack.unpack(archive, staging, src)
        return result to staging
    }

    @Test
    fun rootfsTarExtractsPlainTree() {
        val archive = tar(
            listOf(
                Entry("bin/", dir = true),
                Entry("bin/sh", "#!/bin/sh\n".toByteArray()),
                Entry("etc/", dir = true),
                Entry("etc/os-release", "ID=debian\n".toByteArray()),
            ),
        )
        val (result, staging) = unpack(archive)
        assertEquals(RootfsUnpack.Result.Success(2), result)
        assertEquals("#!/bin/sh\n", File(staging, "bin/sh").readText())
        assertEquals("ID=debian\n", File(staging, "etc/os-release").readText())
    }

    @Test
    fun archiveRootEntryIsSkipped() {
        // Real-world tars open with "./" for the root itself; it must not fail the unpack.
        val archive = tar(
            listOf(
                Entry("./", dir = true),
                Entry("./bin/", dir = true),
                Entry("./bin/sh", "#!/bin/sh\n".toByteArray()),
            ),
        )
        val (result, staging) = unpack(archive)
        assertEquals(RootfsUnpack.Result.Success(1), result)
        assertEquals("#!/bin/sh\n", File(staging, "bin/sh").readText())
    }

    @Test
    fun gzipCompressionIsInflated() {
        val archive = tar(
            listOf(Entry("file.txt", "payload".toByteArray())),
            gzip = true,
        )
        val (result, staging) = unpack(archive, source("rootfs-tar", "gz"))
        assertEquals(RootfsUnpack.Result.Success(1), result)
        assertEquals("payload", File(staging, "file.txt").readText())
    }

    @Test
    fun unknownCompressionIsUnsupported() {
        val archive = tar(listOf(Entry("file.txt", "x".toByteArray())))
        val (result, _) = unpack(archive, source("rootfs-tar", "rar"))
        assertEquals(RootfsUnpack.Result.Unsupported, result)
    }

    @Test
    fun zerotermuxRootfsStripsItsPrefix() {
        val archive = tar(
            listOf(
                Entry("rootfs/", dir = true),
                Entry("rootfs/bin/sh", "sh".toByteArray()),
                Entry("manifest.json", "{}".toByteArray()),
            ),
        )
        val (result, staging) = unpack(archive, source("zerotermux-rootfs"))
        assertEquals(RootfsUnpack.Result.Success(1), result)
        assertTrue(File(staging, "bin/sh").isFile)
        assertTrue(!File(staging, "manifest.json").exists())
    }

    @Test
    fun zerotermuxBackupFindsTheDistroPrefix() {
        val archive = tar(
            listOf(
                Entry("data/data/com.termux/files/home/debian/", dir = true),
                Entry("data/data/com.termux/files/home/debian/bin/sh", "sh".toByteArray()),
                Entry("data/data/com.termux/files/usr/", dir = true),
                Entry("data/data/com.termux/files/usr/bin/tool", "tool".toByteArray()),
            ),
        )
        val (result, staging) = unpack(archive, source("zerotermux-backup"))
        assertEquals(RootfsUnpack.Result.Success(1), result)
        assertTrue(File(staging, "bin/sh").isFile)
        assertTrue(!File(staging, "usr/bin/tool").exists())
    }

    @Test
    fun backupWithoutTheDistroPrefixIsUnsupported() {
        val archive = tar(
            listOf(
                Entry("data/data/com.termux/files/home/", dir = true),
                Entry("other/file", "x".toByteArray()),
            ),
        )
        val (result, _) = unpack(archive, source("zerotermux-backup"))
        assertEquals(RootfsUnpack.Result.Unsupported, result)
    }

    @Test
    fun dotDotEscapeIsUnsafe() {
        val archive = tar(
            listOf(
                Entry("bin/", dir = true),
                Entry("bin/ok", "ok".toByteArray()),
                Entry("bin/../escape", "evil".toByteArray()),
            ),
        )
        val (result, staging) = unpack(archive)
        assertEquals(RootfsUnpack.Result.Unsafe, result)
        assertTrue(!File(staging, "escape").exists())
    }

    @Test
    fun absolutePathCannotEscape() {
        val archive = tar(listOf(Entry("/etc/passwd", "root:x".toByteArray())))
        val (result, staging) = unpack(archive)
        // The tar reader may strip the leading slash before the unpacker sees the name; either
        // way the file can only land inside the staging root, never on the host's /etc.
        assertTrue(
            result == RootfsUnpack.Result.Unsafe || File(staging, "etc/passwd").isFile,
        )
        assertTrue(!File(work, "etc").exists())
    }

    @Test
    fun backslashNameIsUnsafe() {
        val archive = tar(listOf(Entry("bin\\evil", "x".toByteArray())))
        val (result, _) = unpack(archive)
        assertEquals(RootfsUnpack.Result.Unsafe, result)
    }

    @Test
    fun symlinkInsideRootIsStoredRelative() {
        assumePosix()
        val archive = tar(
            listOf(
                Entry("usr/lib/", dir = true),
                Entry("usr/lib/libc.so", "lib".toByteArray()),
                Entry("lib", link = "usr/lib", mode = 0b111_111_111),
            ),
        )
        val (result, staging) = unpack(archive)
        assertEquals(RootfsUnpack.Result.Success(1), result)
        val link = Files.readSymbolicLink(File(staging, "lib").toPath())
        // Stored relative to the link's directory, never absolute, and resolves inside root.
        assertEquals("usr/lib", link.toString())
        assertTrue(Files.exists(File(staging, "lib/libc.so").toPath()))
    }

    @Test
    fun absoluteSymlinkTargetIsRewrittenInside() {
        assumePosix()
        val archive = tar(
            listOf(
                Entry("etc/", dir = true),
                Entry("etc/resolv.conf", "nameserver x\n".toByteArray()),
                // merged-/usr style: /etc/resolv.conf -> /run/resolv.conf would escape; this one
                // points at a file that exists in the image, so it must land inside root.
                Entry("run/", dir = true),
                Entry("run/resolv.conf", "nameserver y\n".toByteArray()),
                Entry("etc/alt.conf", link = "/run/resolv.conf", mode = 0b111_111_111),
            ),
        )
        val (result, staging) = unpack(archive)
        assertEquals(RootfsUnpack.Result.Success(2), result)
        val link = Files.readSymbolicLink(File(staging, "etc/alt.conf").toPath())
        assertTrue(!link.toString().startsWith("/"))
        // ../run/resolv.conf from etc/ resolves to run/resolv.conf inside the root.
        assertTrue(Files.exists(File(staging, "etc/alt.conf").toPath()))
        assertEquals("nameserver y\n", File(staging, "etc/alt.conf").readText())
    }

    @Test
    fun escapingSymlinkIsUnsafe() {
        assumePosix()
        val archive = tar(
            listOf(
                Entry("a/", dir = true),
                Entry("a/link", link = "../../etc/passwd", mode = 0b111_111_111),
            ),
        )
        val (result, _) = unpack(archive)
        assertEquals(RootfsUnpack.Result.Unsafe, result)
    }

    @Test
    fun memberUnderSymlinkedDirectoryIsUnsafe() {
        assumePosix()
        // "d -> ." makes d/l sit in the root on disk while its text says one level down, so
        // "../x" would leave the root; members under a symlink are refused before that.
        val archive = tar(
            listOf(
                Entry("d", link = ".", mode = 0b111_111_111),
                Entry("d/l", link = "../x", mode = 0b111_111_111),
                Entry("l/evil", "x".toByteArray()),
            ),
        )
        val (result, _) = unpack(archive)
        assertEquals(RootfsUnpack.Result.Unsafe, result)
        assertTrue(!File(work, "x").exists())
    }

    @Test
    fun fileReplacesSymlinkInsteadOfFollowingIt() {
        assumePosix()
        val archive = tar(
            listOf(
                Entry("etc/real", "original".toByteArray()),
                Entry("etc/alias", link = "real", mode = 0b111_111_111),
                Entry("etc/alias", "replaced".toByteArray()),
            ),
        )
        val (result, staging) = unpack(archive)
        assertEquals(RootfsUnpack.Result.Success(2), result)
        assertEquals("original", File(staging, "etc/real").readText())
        assertEquals("replaced", File(staging, "etc/alias").readText())
    }

    @Test
    fun hardlinkSharesContent() {
        assumePosix()
        val archive = tar(
            listOf(
                Entry("bin/tool", "binary".toByteArray()),
                Entry("usr/bin/tool", hardlink = "bin/tool"),
            ),
        )
        val (result, staging) = unpack(archive, source("rootfs-tar"))
        assertEquals(RootfsUnpack.Result.Success(1), result)
        assertEquals("binary", File(staging, "usr/bin/tool").readText())
    }

    @Test
    fun onBytesReportsUncompressedProgress() {
        val archive = tar(
            listOf(
                Entry("a", "aaaa".toByteArray()),
                Entry("b", "bbbbbbbb".toByteArray()),
            ),
        )
        val staging = File(work, "staging-progress")
        var last = 0L
        val result = RootfsUnpack.unpack(archive, staging, source("rootfs-tar")) { last = it }
        assertEquals(RootfsUnpack.Result.Success(2), result)
        assertEquals(12L, last)
    }
}
