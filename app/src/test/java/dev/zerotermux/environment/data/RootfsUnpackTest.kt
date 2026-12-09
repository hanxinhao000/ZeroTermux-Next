package dev.zerotermux.environment.data

import dev.zerotermux.environment.RootfsSource
import dev.zerotermux.environment.UnpackFailure
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.FileSystems
import java.nio.file.attribute.PosixFilePermissions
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
        /** Tar typeflag for entries that are not files, dirs, or links (device nodes, fifos). */
        val type: Byte? = null,
        val uid: Int = 0,
        val gid: Int = 0,
    )

    private fun tar(entries: List<Entry>, gzip: Boolean = false): File {
        val file = File(temporaryFolder.root, "archive-${System.nanoTime()}.tar${if (gzip) ".gz" else ""}")
        val raw = FileOutputStream(file)
        val out = if (gzip) TarArchiveOutputStream(GZIPOutputStream(raw)) else TarArchiveOutputStream(raw)
        out.use { tar ->
            entries.forEach { e ->
                val entry = when {
                    e.type != null -> TarArchiveEntry(e.name, e.type)
                    e.dir -> TarArchiveEntry(e.name, TarConstants.LF_DIR)
                    e.link != null -> TarArchiveEntry(e.name, TarConstants.LF_SYMLINK).apply { linkName = e.link }
                    e.hardlink != null -> TarArchiveEntry(e.name, TarConstants.LF_LINK).apply { linkName = e.hardlink }
                    else -> TarArchiveEntry(e.name).apply { size = e.content!!.size.toLong() }
                }
                entry.mode = e.mode
                entry.setUserId(e.uid)
                entry.setGroupId(e.gid)
                tar.putArchiveEntry(entry)
                e.content?.let { tar.write(it) }
                tar.closeArchiveEntry()
            }
        }
        return file
    }

    private fun source(
        format: String,
        compression: String = "none",
        entryPrefix: String? = null,
    ) = RootfsSource(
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
        entryPrefix = entryPrefix,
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
        assertEquals(RootfsUnpack.Result.Failure(UnpackFailure.Unsupported), result)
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
    fun zerotermuxBackupUnpacksTheInspectedPrefix() {
        val archive = tar(
            listOf(
                Entry("data/data/com.termux/files/home/debian/", dir = true),
                Entry("data/data/com.termux/files/home/debian/bin/sh", "sh".toByteArray()),
                Entry("data/data/com.termux/files/usr/", dir = true),
                Entry("data/data/com.termux/files/usr/bin/tool", "tool".toByteArray()),
            ),
        )
        val (result, staging) = unpack(
            archive,
            source("zerotermux-backup", entryPrefix = "data/data/com.termux/files/home/debian"),
        )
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
        val (result, _) = unpack(
            archive,
            source("zerotermux-backup", entryPrefix = "data/data/com.termux/files/home/debian"),
        )
        assertEquals(RootfsUnpack.Result.Failure(UnpackFailure.Unsupported), result)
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
        assertEquals(
            RootfsUnpack.Result.Failure(UnpackFailure.Unsafe, entry = "bin/../escape"),
            result,
        )
        assertTrue(!File(staging, "escape").exists())
    }

    @Test
    fun absolutePathCannotEscape() {
        val archive = tar(listOf(Entry("/etc/passwd", "root:x".toByteArray())))
        val (result, staging) = unpack(archive)
        // The tar reader may strip the leading slash before the unpacker sees the name; either
        // way the file can only land inside the staging root, never on the host's /etc.
        assertTrue(
            (result as? RootfsUnpack.Result.Failure)?.kind == UnpackFailure.Unsafe ||
                File(staging, "etc/passwd").isFile,
        )
        assertTrue(!File(work, "etc").exists())
    }

    @Test
    fun backslashInNameIsAnOrdinaryCharacter() {
        // systemd escapes '-' as \x2d inside unit names, so real rootfs archives (Ubuntu
        // 26.04's usr/lib/systemd/system/) carry members like
        // system-systemd\x2dcryptsetup.slice. On Linux a backslash is just a filename
        // character; refusing it failed the whole install deterministically.
        val archive = tar(
            listOf(
                Entry("usr/lib/systemd/system/", dir = true),
                Entry(
                    "usr/lib/systemd/system/system-systemd\\x2dcryptsetup.slice",
                    "[Unit]\n".toByteArray(),
                ),
            ),
        )
        val (result, staging) = unpack(archive)
        assertEquals(RootfsUnpack.Result.Success(1), result)
        assertEquals(
            "[Unit]\n",
            File(staging, "usr/lib/systemd/system/system-systemd\\x2dcryptsetup.slice").readText(),
        )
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
    fun sameDirectorySymlinkInSubdirectoryStaysPut() {
        assumePosix()
        // Alpine-style applet links: bin/sh -> busybox resolves inside bin/, so the stored
        // text must stay "busybox" — not gain a ".." that lands on a nonexistent root file.
        val archive = tar(
            listOf(
                Entry("bin/", dir = true),
                Entry("bin/busybox", "elf".toByteArray()),
                Entry("bin/sh", link = "busybox", mode = 0b111_111_111),
                Entry("bin/ash", link = "busybox", mode = 0b111_111_111),
            ),
        )
        val (result, staging) = unpack(archive)
        assertEquals(RootfsUnpack.Result.Success(1), result)
        assertEquals(
            "busybox",
            Files.readSymbolicLink(File(staging, "bin/sh").toPath()).toString(),
        )
        assertTrue(Files.exists(File(staging, "bin/sh").toPath()))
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
    fun escapingSymlinkIsClampedToTheGuestRoot() {
        assumePosix()
        // In the guest, /a/../../etc/passwd resolves to /etc/passwd — ".." cannot climb above
        // the root. The stored link must resolve the same way inside the staging root instead
        // of being refused or pointing outside it on the host.
        val archive = tar(
            listOf(
                Entry("a/", dir = true),
                Entry("etc/passwd", "root:x:0:0::/root:/bin/sh\n".toByteArray()),
                Entry("a/link", link = "../../etc/passwd", mode = 0b111_111_111),
            ),
        )
        val (result, staging) = unpack(archive)
        assertEquals(RootfsUnpack.Result.Success(1), result)
        val stored = Files.readSymbolicLink(File(staging, "a/link").toPath()).toString()
        assertEquals("../etc/passwd", stored)
        // Resolve the stored link textually from its directory: it must land inside staging.
        val resolved = File(staging, "a").toPath().resolve(stored).normalize()
        assertEquals(File(staging, "etc/passwd").toPath(), resolved)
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
        assertEquals(
            RootfsUnpack.Result.Failure(UnpackFailure.Unsafe, entry = "d/l"),
            result,
        )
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
    fun ownershipManifestRecordsOnlyTheExceptions() {
        // The manifest is what the chroot ownership restore replays through su: only entries
        // whose owner or special mode bits differ from plain root:root rwx may appear.
        val archive = tar(
            listOf(
                Entry("bin/", dir = true),
                Entry("bin/sh", "sh".toByteArray()),
                Entry("bin/sudo", "sudo".toByteArray(), mode = 0b100_111_101_101), // 4755 setuid
                Entry("var/", dir = true, gid = 1),
                Entry("var/log", "x".toByteArray(), uid = 1, gid = 2),
            ),
        )
        val staging = File(work, "staging-own")
        val owners = File(work, "owners.json")
        val result = RootfsUnpack.unpack(archive, staging, source("rootfs-tar"), owners)
        assertEquals(RootfsUnpack.Result.Success(3), result)
        val entries = ChrootOwnership.manifestEntries(owners.readText())
        // The recreated /tmp joins the exceptions with its sticky bit.
        assertEquals(4, entries.size)
        assertTrue(entries.any { it.path == "bin/sudo" && it.uid == 0 && it.gid == 0 && it.mode == 0b100_111_101_101 })
        assertTrue(entries.any { it.path == "var" && it.gid == 1 })
        assertTrue(entries.any { it.path == "var/log" && it.uid == 1 && it.gid == 2 })
        assertTrue(entries.any { it.path == "tmp" && it.uid == 0 && it.gid == 0 && it.mode == 0b001_111_111_111 })
        assertTrue(entries.none { it.path == "bin/sh" || it.path == "bin" })
    }

    @Test
    fun unsafeEntriesNeverReachTheOwnershipManifest() {
        // An entry the boundary checks refuse aborts the unpack before the manifest is
        // written, so nothing rejected can be replayed through su on a later chroot start.
        val archive = tar(
            listOf(
                Entry("bin/../escape", "evil".toByteArray(), uid = 1, gid = 2, mode = 0b100_111_101_101),
            ),
        )
        val owners = File(work, "owners-unsafe.json")
        val result = RootfsUnpack.unpack(
            archive, File(work, "staging-unsafe-own"), source("rootfs-tar"), owners,
        )
        assertEquals(
            RootfsUnpack.Result.Failure(UnpackFailure.Unsafe, entry = "bin/../escape"),
            result,
        )
        assertTrue(!owners.exists())
    }

    @Test
    fun missingMountPointDirsAreRecreated() {
        assumePosix()
        // Exports keep proc/sys/dev/tmp/run out of the package; the unpacker puts the
        // empty directories back so binds and mounts have somewhere to land, and the
        // ownership manifest carries /tmp's sticky bit for the chroot first start.
        val archive = tar(
            listOf(
                Entry("bin/", dir = true),
                Entry("bin/sh", "sh".toByteArray()),
            ),
        )
        val staging = File(work, "staging-mounts")
        val owners = File(work, "owners-mounts.json")
        val result = RootfsUnpack.unpack(archive, staging, source("rootfs-tar"), owners)
        assertEquals(RootfsUnpack.Result.Success(1), result)
        listOf("proc", "sys", "dev", "run", "tmp").forEach {
            assertTrue("$it should be recreated", File(staging, it).isDirectory)
        }
        assertEquals(
            PosixFilePermissions.fromString("rwxrwxrwx"),
            Files.getPosixFilePermissions(File(staging, "tmp").toPath()),
        )
        val entries = ChrootOwnership.manifestEntries(owners.readText())
        val tmp = entries.filter { it.path == "tmp" }
        assertEquals(1, tmp.size)
        assertEquals(0, tmp[0].uid)
        assertEquals(0, tmp[0].gid)
        assertEquals(0b001_111_111_111, tmp[0].mode)
        assertTrue(entries.none { it.path == "proc" || it.path == "sys" || it.path == "dev" || it.path == "run" })
    }

    @Test
    fun existingTmpKeepsItsArchiveMode() {
        assumePosix()
        // The unpacker fills only the gaps: a rootfs that carries tmp/ keeps exactly what
        // the tar said, and the manifest gains no synthetic tmp entry.
        val archive = tar(
            listOf(
                Entry("bin/sh", "sh".toByteArray()),
                Entry("tmp/", dir = true, mode = 0b111_000_000),
                Entry("tmp/keep", "x".toByteArray()),
            ),
        )
        val staging = File(work, "staging-tmp-kept")
        val owners = File(work, "owners-tmp-kept.json")
        val result = RootfsUnpack.unpack(archive, staging, source("rootfs-tar"), owners)
        assertEquals(RootfsUnpack.Result.Success(2), result)
        assertEquals(
            PosixFilePermissions.fromString("rwx------"),
            Files.getPosixFilePermissions(File(staging, "tmp").toPath()),
        )
        assertEquals("x", File(staging, "tmp/keep").readText())
        assertTrue(ChrootOwnership.manifestEntries(owners.readText()).none { it.path == "tmp" })
        listOf("proc", "sys", "dev", "run").forEach {
            assertTrue(File(staging, it).isDirectory)
        }
    }

    @Test
    fun tmpSymlinkIsNotReplaced() {
        assumePosix()
        // "Leave existing entries alone" covers links too: a rootfs that points /tmp
        // somewhere keeps the link instead of getting a real directory.
        val archive = tar(
            listOf(
                Entry("bin/sh", "sh".toByteArray()),
                Entry("tmp", link = "var/tmp", mode = 0b111_111_111),
            ),
        )
        val staging = File(work, "staging-tmp-link")
        val result = RootfsUnpack.unpack(archive, staging, source("rootfs-tar"))
        assertEquals(RootfsUnpack.Result.Success(1), result)
        assertTrue(Files.isSymbolicLink(File(staging, "tmp").toPath()))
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

    @Test
    fun deviceNodesAndFifosAreSkipped() {
        assumePosix()
        // A userspace rootfs cannot host device nodes or fifos; they are skipped outright
        // instead of becoming regular files.
        val archive = tar(
            listOf(
                Entry("dev/", dir = true),
                Entry("dev/null", type = TarConstants.LF_CHR),
                Entry("dev/zero", type = TarConstants.LF_CHR),
                Entry("run/", dir = true),
                Entry("run/initctl", type = TarConstants.LF_FIFO),
                Entry("bin/sh", "sh".toByteArray()),
            ),
        )
        val (result, staging) = unpack(archive)
        assertEquals(RootfsUnpack.Result.Success(1), result)
        assertTrue(File(staging, "bin/sh").isFile)
        assertTrue(!File(staging, "dev/null").exists())
        assertTrue(!File(staging, "dev/zero").exists())
        assertTrue(!File(staging, "run/initctl").exists())
    }

    @Test
    fun unpackedSizeIsCapped() {
        val archive = tar(
            listOf(
                Entry("a", "aaaa".toByteArray()),
                Entry("b", "bbbbbbbb".toByteArray()),
            ),
        )
        val staging = File(work, "staging-capped")
        // A cap below the archive's real content fails deterministically instead of writing it.
        val result = RootfsUnpack.unpack(
            archive, staging, source("rootfs-tar"), maxUnpackedBytes = 10,
        )
        assertEquals(
            RootfsUnpack.Result.Failure(
                UnpackFailure.TooLarge, entry = "b",
                message = "unpacked archive exceeds the size limit",
            ),
            result,
        )
        // And the declared size alone can trip the cap before any bytes are written.
        val huge = tar(listOf(Entry("big", ByteArray(64) { 'x'.code.toByte() })))
        val capped = RootfsUnpack.unpack(
            huge, File(work, "staging-capped-2"), source("rootfs-tar"), maxUnpackedBytes = 8,
        )
        assertEquals(
            RootfsUnpack.Result.Failure(
                UnpackFailure.TooLarge, entry = "big",
                message = "unpacked archive exceeds the size limit",
            ),
            capped,
        )
    }

    @Test
    fun malformedArchivesNeverThrow() {
        // Whatever the tar reader makes of a broken archive, unpack must return a Result —
        // a thrown header error would crash the install instead of failing it cleanly.
        listOf(
            "garbage-not-a-tar".toByteArray(),
            ByteArray(512) { (it % 251).toByte() },
            ByteArray(600) { 'a'.code.toByte() },
        ).forEach { bytes ->
            val archive = File(temporaryFolder.root, "bad-${System.nanoTime()}.tar")
            archive.writeBytes(bytes)
            val result = RootfsUnpack.unpack(archive, File(work, "staging-${System.nanoTime()}"), source("rootfs-tar"))
            assertTrue(
                "malformed archive must not succeed: $result",
                result !is RootfsUnpack.Result.Success,
            )
        }
    }
}
