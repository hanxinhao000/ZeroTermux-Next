package dev.zerotermux.environment.data

import com.github.luben.zstd.ZstdOutputStream
import dev.zerotermux.common.deleteTree
import dev.zerotermux.environment.RootfsSource
import dev.zerotermux.environment.UnpackFailure
import dev.zerotermux.runtime.data.RootfsSetup
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.FileSystems
import java.nio.file.LinkOption
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.zip.GZIPOutputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    private fun tar(entries: List<Entry>, compression: String = "none"): File {
        val ext = when (compression) {
            "gz" -> ".gz"
            "zst" -> ".zst"
            else -> ""
        }
        val file = File(temporaryFolder.root, "archive-${System.nanoTime()}.tar$ext")
        val raw = FileOutputStream(file)
        val out = when (compression) {
            "gz" -> TarArchiveOutputStream(GZIPOutputStream(raw))
            "zst" -> TarArchiveOutputStream(ZstdOutputStream(raw))
            else -> TarArchiveOutputStream(raw)
        }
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
        val result = RootfsUnpack.unpack(archive, staging, staging, src)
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
            compression = "gz",
        )
        val (result, staging) = unpack(archive, source("rootfs-tar", "gz"))
        assertEquals(RootfsUnpack.Result.Success(1), result)
        assertEquals("payload", File(staging, "file.txt").readText())
    }

    @Test
    fun zstdCompressionIsInflated() {
        val archive = tar(
            listOf(Entry("file.txt", "payload".toByteArray())),
            compression = "zst",
        )
        val (result, staging) = unpack(archive, source("rootfs-tar", "zst"))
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
    fun termuxBackupWithMembersAtTheRootUnpacksWithAnEmptyPrefix() {
        // termux-backup writes "./usr/..." with nothing around it.
        val archive = tar(
            listOf(
                Entry("./usr/", dir = true),
                Entry("./usr/bin/", dir = true),
                Entry("./usr/bin/tool", "tool".toByteArray()),
            ),
        )
        val (result, staging) = unpack(archive, source("zerotermux-backup", entryPrefix = ""))
        assertEquals(RootfsUnpack.Result.Success(1), result)
        assertTrue(File(staging, "usr/bin/tool").isFile)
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
            RootfsUnpack.Result.Failure(
                UnpackFailure.Unsafe,
                entry = "bin/../escape",
                message = "member path has a dot or empty segment: bin/../escape",
            ),
            result,
        )
        assertTrue(!File(staging, "escape").exists())
    }

    @Test
    fun blankSymlinkTargetIsUnsafeWithItsReason() {
        // The verdict names the member and the rule: a link with no target text cannot be
        // written inside the root, and the log must say which check refused it.
        val archive = tar(
            listOf(
                Entry("bin/", dir = true),
                Entry("bin/sh", link = ""),
            ),
        )
        val (result, _) = unpack(archive)
        assertEquals(
            RootfsUnpack.Result.Failure(
                UnpackFailure.Unsafe,
                entry = "bin/sh",
                message = "symlink has an empty target",
            ),
            result,
        )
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
    fun leakedSourceRootfsLinkIsReanchored() {
        assumePosix()
        // A .l2s link an export could not map ships with the source environment's
        // host-absolute backing path; inside that environment it named a file in
        // its own rootfs, so the stored link must name the same guest path here —
        // never a path that resolves into the other environment's files.
        val archive = tar(
            listOf(
                Entry("var/lib/dpkg/", dir = true),
                Entry(
                    "var/lib/dpkg/.l2s.status0001.0001",
                    "status".toByteArray(),
                ),
                Entry(
                    "var/lib/dpkg/.l2s.status0001",
                    link = "/data/user/0/dev.zerotermux/files/environments/5/rootfs" +
                        "/var/lib/dpkg/.l2s.status0001.0001",
                    mode = 0b111_111_111,
                ),
                Entry(
                    "var/lib/dpkg/status-old",
                    link = "/data/data/dev.zerotermux/files/environments/5/rootfs" +
                        "/var/lib/dpkg/.l2s.status0001",
                    mode = 0b111_111_111,
                ),
            ),
        )
        val (result, staging) = unpack(archive)
        assertEquals(RootfsUnpack.Result.Success(1), result)
        assertEquals(
            ".l2s.status0001.0001",
            Files.readSymbolicLink(File(staging, "var/lib/dpkg/.l2s.status0001").toPath()).toString(),
        )
        assertEquals(
            ".l2s.status0001",
            Files.readSymbolicLink(File(staging, "var/lib/dpkg/status-old").toPath()).toString(),
        )
        // Both names resolve to this rootfs's own backing file.
        assertEquals(
            "status",
            File(staging, "var/lib/dpkg/status-old").readText(),
        )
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
    fun termuxPrefixAbsoluteLinkResolvesIntoTheTree() {
        assumePosix()
        // A Termux backup spells links inside the files prefix absolute; with the files
        // dir as guest root the target maps into the unpacked tree instead of dangling.
        val prefix = "data/data/com.termux/files/"
        val archive = tar(
            listOf(
                Entry("${prefix}usr/bin/", dir = true),
                Entry("${prefix}usr/bin/nano", "nano".toByteArray()),
                Entry(
                    "${prefix}usr/bin/editor",
                    link = "/data/data/com.termux/files/usr/bin/nano",
                    mode = 0b111_111_111,
                ),
                Entry(
                    "${prefix}usr/bin/sh",
                    link = "/system/bin/sh",
                    mode = 0b111_111_111,
                ),
                Entry("${prefix}home/", dir = true),
                Entry("${prefix}home/doc", "doc".toByteArray()),
            ),
        )
        val staging = File(work, "staging-termux")
        val result = RootfsUnpack.unpack(
            archive, staging, staging,
            source("zerotermux-backup", entryPrefix = "data/data/com.termux/files"),
            guestRoot = "/data/data/com.termux/files",
        )
        assertEquals(RootfsUnpack.Result.Success(2), result)
        val bin = File(staging, "usr/bin")
        // The in-prefix target re-anchored into the tree: stored relative, resolves.
        val stored = Files.readSymbolicLink(File(bin, "editor").toPath()).toString()
        assertFalse(stored.startsWith("/"))
        assertEquals("nano", File(bin, "editor").readText())
        // The host path outside the prefix is stored verbatim, never re-anchored.
        assertEquals(
            "/system/bin/sh",
            Files.readSymbolicLink(File(bin, "sh").toPath()).toString(),
        )
    }

    @Test
    fun guestRootPrefixMatchNeedsTheWholeSegment() {
        assumePosix()
        // "/data/data/com.termux/files-old/x" shares the guest root's text prefix but not
        // its path: it is outside the prefix and stays a verbatim host path.
        val prefix = "data/data/com.termux/files/"
        val archive = tar(
            listOf(
                Entry("${prefix}usr/bin/", dir = true),
                Entry("${prefix}usr/bin/tool", "tool".toByteArray()),
                Entry(
                    "${prefix}usr/bin/odd",
                    link = "/data/data/com.termux/files-old/usr/bin/tool",
                    mode = 0b111_111_111,
                ),
            ),
        )
        val staging = File(work, "staging-termux-edge")
        val result = RootfsUnpack.unpack(
            archive, staging, staging,
            source("zerotermux-backup", entryPrefix = "data/data/com.termux/files"),
            guestRoot = "/data/data/com.termux/files",
        )
        assertEquals(RootfsUnpack.Result.Success(1), result)
        assertEquals(
            "/data/data/com.termux/files-old/usr/bin/tool",
            Files.readSymbolicLink(File(staging, "usr/bin/odd").toPath()).toString(),
        )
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
            RootfsUnpack.Result.Failure(
                UnpackFailure.Unsafe,
                entry = "d/l",
                message = "member path crosses a symlinked directory: d/l",
            ),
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
    fun hardlinkGroupLandsInLink2SymlinkShape() {
        assumePosix()
        // The on-disk shape is exactly what PRoot's --link2symlink writes for
        // link(2): every name a symlink to one indirection, the indirection a
        // symlink to the data file, whose name carries the live link count —
        // and every link text an absolute host path under the rootfs's final
        // location, not the staging directory's own spelling.
        val archive = tar(
            listOf(
                Entry("bin/", dir = true),
                Entry("bin/tool", "binary".toByteArray()),
                Entry("bin/tool2", hardlink = "bin/tool"),
            ),
        )
        val finalRoot = File(work, "final-rootfs")
        val staging = File(work, "staging-l2s")
        val result = RootfsUnpack.unpack(archive, staging, finalRoot, source("rootfs-tar"))
        assertEquals(RootfsUnpack.Result.Success(1), result)

        val root = finalRoot.canonicalFile.toPath().toString()
        val indirection = File(staging, "bin/.l2s.tool0001")
        val backing = File(staging, "bin/.l2s.tool0001.0002")
        assertTrue(Files.isSymbolicLink(indirection.toPath()))
        assertTrue(Files.isRegularFile(backing.toPath(), LinkOption.NOFOLLOW_LINKS))
        // The indirection points at the backing file; member names point at the
        // indirection — every link text an absolute host path under the rootfs's
        // final location, so the staging rename keeps them valid.
        assertEquals("$root/bin/.l2s.tool0001.0002", Files.readSymbolicLink(indirection.toPath()).toString())
        listOf("bin/tool", "bin/tool2").forEach { name ->
            val link = File(staging, name)
            assertTrue("$name should be a symlink", Files.isSymbolicLink(link.toPath()))
            assertEquals(
                "$root/bin/.l2s.tool0001",
                Files.readSymbolicLink(link.toPath()).toString(),
            )
        }
        // After the staging directory lands at its final path every name resolves
        // to the one backing file.
        assertTrue(staging.renameTo(finalRoot))
        listOf("bin/tool", "bin/tool2").forEach { name ->
            assertEquals(name, "binary", File(finalRoot, name).readText())
        }
    }

    @Test
    fun hardlinkGroupOfThreeAcrossDirectoriesCountsAllNames() {
        assumePosix()
        // Three names share one backing file: the count suffix is the number of
        // names, and the ".l2s." machinery sits beside the content holder —
        // members in other directories point at it by absolute path.
        val archive = tar(
            listOf(
                Entry("a/", dir = true),
                Entry("a/x", "data".toByteArray()),
                Entry("b/", dir = true),
                Entry("b/y", hardlink = "a/x"),
                Entry("c/", dir = true),
                Entry("c/z", hardlink = "a/x"),
            ),
        )
        val (result, staging) = unpack(archive)
        assertEquals(RootfsUnpack.Result.Success(1), result)

        val root = staging.canonicalFile.toPath().toString()
        val indirection = File(staging, "a/.l2s.x0001")
        val backing = File(staging, "a/.l2s.x0001.0003")
        assertEquals("$root/a/.l2s.x0001.0003", Files.readSymbolicLink(indirection.toPath()).toString())
        assertEquals("data", backing.readText())
        listOf("a/x", "b/y", "c/z").forEach { name ->
            assertEquals(
                name,
                "$root/a/.l2s.x0001",
                Files.readSymbolicLink(File(staging, name).toPath()).toString(),
            )
            assertEquals(name, "data", File(staging, name).readText())
        }
    }

    @Test
    fun hardlinkChainCollapsesIntoOneGroup() {
        assumePosix()
        // b links to a and c links to b: tar records no order, so both resolve
        // through the chain to the content holder and join its single group.
        val archive = tar(
            listOf(
                Entry("f", "payload".toByteArray()),
                Entry("g", hardlink = "f"),
                Entry("h", hardlink = "g"),
            ),
        )
        val (result, staging) = unpack(archive)
        assertEquals(RootfsUnpack.Result.Success(1), result)

        val root = staging.canonicalFile.toPath().toString()
        assertTrue(Files.isRegularFile(File(staging, ".l2s.f0001.0003").toPath(), LinkOption.NOFOLLOW_LINKS))
        listOf("f", "g", "h").forEach { name ->
            assertEquals(
                name,
                "$root/.l2s.f0001",
                Files.readSymbolicLink(File(staging, name).toPath()).toString(),
            )
        }
    }

    @Test
    fun hardlinkTargetUnderEntryPrefixMapsLikeMemberNames() {
        assumePosix()
        // A zerotermux-rootfs member and its hard link both sit under the
        // "rootfs/" prefix; after stripping, the group lands at the tree root
        // with link texts under the final root, not under "rootfs/".
        val archive = tar(
            listOf(
                Entry("rootfs/bin/", dir = true),
                Entry("rootfs/bin/tool", "elf".toByteArray()),
                Entry("rootfs/usr/bin/", dir = true),
                Entry("rootfs/usr/bin/tool", hardlink = "rootfs/bin/tool"),
            ),
        )
        val finalRoot = File(work, "env-rootfs")
        val staging = File(work, "staging-prefix-l2s")
        val result = RootfsUnpack.unpack(
            archive, staging, finalRoot, source("zerotermux-rootfs"),
        )
        assertEquals(RootfsUnpack.Result.Success(1), result)

        val root = finalRoot.canonicalFile.toPath().toString()
        assertEquals(
            "$root/bin/.l2s.tool0001",
            Files.readSymbolicLink(File(staging, "bin/tool").toPath()).toString(),
        )
        assertEquals(
            "$root/bin/.l2s.tool0001",
            Files.readSymbolicLink(File(staging, "usr/bin/tool").toPath()).toString(),
        )
        // Once staging lands at the environment rootfs the prefixed group's links resolve.
        assertTrue(staging.renameTo(finalRoot))
        assertEquals("elf", File(finalRoot, "usr/bin/tool").readText())
    }

    @Test
    fun hardlinkOntoSymlinkMemberBecomesTheSameLink() {
        assumePosix()
        // link(2) on a symlink links the link itself, not its target: the hard
        // link member becomes a link resolving to the same guest path.
        val archive = tar(
            listOf(
                Entry("real/", dir = true),
                Entry("real/file", "content".toByteArray()),
                Entry("d1/", dir = true),
                Entry("d1/s", link = "../real/file", mode = 0b111_111_111),
                Entry("d2/", dir = true),
                Entry("d2/h", hardlink = "d1/s"),
            ),
        )
        val (result, staging) = unpack(archive)
        assertEquals(RootfsUnpack.Result.Success(1), result)
        // h resolves to the same file s does — through its own relative text.
        assertEquals("content", File(staging, "d2/h").readText())
        val stored = Files.readSymbolicLink(File(staging, "d2/h").toPath()).toString()
        assertTrue(!stored.startsWith("/"))
        val resolved = File(staging, "d2").toPath().resolve(stored).normalize()
        assertEquals(File(staging, "real/file").toPath(), resolved)
    }

    @Test
    fun hardlinkToMissingMemberIsUnsafe() {
        val archive = tar(
            listOf(
                Entry("bin/ok", "ok".toByteArray()),
                Entry("bin/dangling", hardlink = "bin/gone"),
            ),
        )
        val (result, _) = unpack(archive)
        assertEquals(
            RootfsUnpack.Result.Failure(
                UnpackFailure.Unsafe,
                entry = "bin/dangling",
                message = "hard link target is not a regular file: bin/gone",
            ),
            result,
        )
    }

    @Test
    fun hardlinkGroupRecordsBackingFileOwnership() {
        // The ".l2s." data file is the real file the chown/chmod restore must
        // reach; member names are links whose metadata only lstat can see.
        val archive = tar(
            listOf(
                Entry("bin/", dir = true),
                Entry("bin/sudo", "sudo".toByteArray(), mode = 0b100_111_101_101),
                Entry("bin/sudo2", hardlink = "bin/sudo", mode = 0b100_111_101_101),
            ),
        )
        val staging = File(work, "staging-l2s-own")
        val owners = File(work, "owners-l2s.json")
        val result = RootfsUnpack.unpack(archive, staging, staging, source("rootfs-tar"), owners)
        assertEquals(RootfsUnpack.Result.Success(1), result)
        val entries = ChrootOwnership.manifestEntries(owners.readText())
        assertTrue(
            entries.any {
                it.path == "bin/.l2s.sudo0001.0002" && it.mode == 0b100_111_101_101
            },
        )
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
        val result = RootfsUnpack.unpack(archive, staging, staging, source("rootfs-tar"), owners)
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
            archive, File(work, "staging-unsafe-own"), File(work, "staging-unsafe-own"),
            source("rootfs-tar"), owners,
        )
        assertEquals(
            RootfsUnpack.Result.Failure(
                UnpackFailure.Unsafe,
                entry = "bin/../escape",
                message = "member path has a dot or empty segment: bin/../escape",
            ),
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
        val result = RootfsUnpack.unpack(archive, staging, staging, source("rootfs-tar"), owners)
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
        val result = RootfsUnpack.unpack(archive, staging, staging, source("rootfs-tar"), owners)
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
        val result = RootfsUnpack.unpack(archive, staging, staging, source("rootfs-tar"))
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
        val result = RootfsUnpack.unpack(
            archive, staging, staging, source("rootfs-tar"), onBytes = { last = it },
        )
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
            archive, staging, staging, source("rootfs-tar"), maxUnpackedBytes = 10,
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
            huge, File(work, "staging-capped-2"), File(work, "staging-capped-2"),
            source("rootfs-tar"), maxUnpackedBytes = 8,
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
            val bad = File(work, "staging-${System.nanoTime()}")
            val result = RootfsUnpack.unpack(archive, bad, bad, source("rootfs-tar"))
            assertTrue(
                "malformed archive must not succeed: $result",
                result !is RootfsUnpack.Result.Success,
            )
        }
    }

    @Test
    fun readOnlyDirectoriesKeepOwnerRwxForSetupAndDelete() {
        assumePosix()
        // Distro tarballs (openSUSE, Fedora) seal directories as 0555; unpacking must keep
        // owner rwx so RootfsSetup and deleteTree succeed without EACCES.
        val archive = tar(
            listOf(
                Entry("etc/", dir = true, mode = 0b101_101_101),
                Entry("opt/", dir = true, mode = 0b101_101_101),
                Entry("bin/sh", "#!/bin/sh\n".toByteArray(), mode = 0b111_101_101),
            ),
        )
        val (result, staging) = unpack(archive)
        assertEquals(RootfsUnpack.Result.Success(1), result)
        for (dirName in listOf("etc", "opt")) {
            val perms = Files.getPosixFilePermissions(File(staging, dirName).toPath())
            assertTrue("$dirName must be owner-writable", PosixFilePermission.OWNER_WRITE in perms)
            assertTrue("$dirName must be owner-readable", PosixFilePermission.OWNER_READ in perms)
            assertTrue("$dirName must be owner-executable", PosixFilePermission.OWNER_EXECUTE in perms)
        }
        RootfsSetup.configure(staging, "u0_a1", emptyList(), archLinux = false)
        assertTrue(File(staging, "etc/resolv.conf").isFile)
        assertTrue(File(staging, "etc/hosts").isFile)
        assertTrue(deleteTree(staging.toPath()))
    }
}
