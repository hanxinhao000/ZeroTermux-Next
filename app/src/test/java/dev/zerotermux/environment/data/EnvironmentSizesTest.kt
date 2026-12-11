package dev.zerotermux.environment.data

import dev.zerotermux.common.listDirEntries
import dev.zerotermux.environment.formatBytes
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EnvironmentSizesTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `directory size sums files without following symlinks`() {
        val root = folder.newFolder("env")
        File(root, "a.bin").writeBytes(ByteArray(100))
        File(root, "sub").mkdirs()
        File(root, "sub/b.bin").writeBytes(ByteArray(50))
        // A symlink must count its own bytes, never the target's; some CI users lack the
        // privilege to create one, in which case the link simply does not exist.
        val outside = folder.newFile("outside.bin").apply { writeBytes(ByteArray(4096)) }
        val linked = runCatching {
            java.nio.file.Files.createSymbolicLink(File(root, "link").toPath(), outside.toPath())
        }.isSuccess
        val size = directorySizeBytes(root)
        if (linked) {
            // 150 real bytes + the link's own path-length bytes; the target's 4096 never counts.
            assertTrue(size in 150 until 1000)
        } else {
            assertEquals(150L, size)
        }
        assertEquals(0L, directorySizeBytes(File(root, "missing")))
    }

    @Test
    fun `directory size does not cross into mounted filesystems`() {
        val root = folder.newFolder("env")
        File(root, "a.bin").writeBytes(ByteArray(100))
        File(root, "sub").mkdirs()
        File(root, "sub/b.bin").writeBytes(ByteArray(50))
        val mounted = File(root, "mnt").apply { mkdirs() }
        File(mounted, "huge.bin").writeBytes(ByteArray(4096))

        // A path listed in the mount table is a mount point: what sits inside
        // belongs to the mounted filesystem — a live /sdcard bind once added
        // gigabytes of shared storage to a running environment's reported size.
        assertEquals(150L, directorySizeBytes(root, setOf(mounted.canonicalPath)))
    }

    @Test
    fun `mount points outside the root keep counting everything`() {
        val root = folder.newFolder("env")
        File(root, "sub").mkdirs()
        File(root, "sub/b.bin").writeBytes(ByteArray(50))
        val mounted = File(root, "mnt").apply { mkdirs() }
        File(mounted, "huge.bin").writeBytes(ByteArray(4096))

        // Only mount points under the walked root bound the walk — unrelated
        // mounts, and an unreadable mount table, keep the old behavior.
        assertEquals(4146L, directorySizeBytes(root, emptySet()))
        assertEquals(4146L, directorySizeBytes(root, setOf("/proc", "/sys")))
    }

    @Test
    fun `a mount point on another device is not entered`() {
        val root = folder.newFolder("env")
        File(root, "a.bin").writeBytes(ByteArray(100))
        val mounted = File(root, "mnt").apply { mkdirs() }
        File(mounted, "huge.bin").writeBytes(ByteArray(4096))

        // st_dev differs from the parent's: the mount carries another filesystem
        // (a /sdcard fuse bind, a proc/sys mask) and its files are not the env's.
        val stats = mapOf(
            root to FileStat(7, 1, 1, 0),
            mounted to FileStat(9, 2, 1, 0),
        )
        assertEquals(100L, directorySizeBytes(root, setOf(mounted.canonicalPath)) { stats[it] })
    }

    @Test
    fun `a same device bind mount still counts its files`() {
        val root = folder.newFolder("env")
        File(root, "a.bin").writeBytes(ByteArray(100))
        // ruri bind-mounts the rootfs onto itself and app directories into it:
        // same device, same files. Skipping every mount point once reported a
        // running environment as 5 KB because its whole rootfs is a mount point.
        val bound = File(root, "rootfs").apply { mkdirs() }
        File(bound, "huge.bin").writeBytes(ByteArray(4096))
        val stats = mapOf(
            root to FileStat(7, 1, 1, 0),
            bound to FileStat(7, 2, 1, 0),
        )
        assertEquals(4196L, directorySizeBytes(root, setOf(bound.canonicalPath)) { stats[it] })
    }

    @Test
    fun `directory size counts hardlinked files once`() {
        val root = folder.newFolder("env")
        File(root, "a.bin").writeBytes(ByteArray(100))
        File(root, "b.bin").writeBytes(ByteArray(100))
        File(root, "c.bin").writeBytes(ByteArray(7))
        File(root, "d.bin").writeBytes(ByteArray(5))

        // a.bin and b.bin are two names for one inode — the way uutils coreutils
        // ships files hardlinked together; counting both inflated an env to 1.8 GB.
        // d.bin has no stat entry: an unreadable stat keeps counting its bytes.
        val stats = mapOf(
            File(root, "a.bin") to FileStat(1, 10, 2, 100),
            File(root, "b.bin") to FileStat(1, 10, 2, 100),
            File(root, "c.bin") to FileStat(1, 11, 1, 7),
        )
        assertEquals(112L, directorySizeBytes(root, emptySet()) { stats[it] })
    }

    @Test
    fun `directory size survives names that are not valid UTF-8`() {
        // java.io cannot mint such names — every String encodes as UTF-8 — while a Linux
        // guest creates them freely. On Android, File.listFiles on one aborts the whole
        // process; the walk must stay on byte-preserving nio Paths instead. Filesystems
        // that reject non-UTF-8 names outright (macOS) cannot express the scenario.
        assumeTrue("python3 needed to mint raw-byte names", python3Works())
        val root = folder.newFolder("env")
        assumeTrue("filesystem refuses raw-byte names", mintRawByteTree(root))
        // badname-\xff\xfe holds one byte; "link" points at it, so the link's own size is
        // the target path's 10 bytes while the target's content never counts.
        assertEquals(11L, directorySizeBytes(root))
        assertEquals(2, listDirEntries(root.toPath()).size)
    }

    private fun python3Works(): Boolean = runCatching {
        ProcessBuilder("python3", "-c", "pass").start().waitFor() == 0
    }.getOrDefault(false)

    private fun mintRawByteTree(root: File): Boolean {
        val script = """
            import os, sys
            d = os.fsencode(sys.argv[1])
            name = b"badname-\xff\xfe"
            fd = os.open(os.path.join(d, name), os.O_WRONLY | os.O_CREAT, 0o644)
            os.write(fd, b"x")
            os.close(fd)
            os.symlink(name, os.path.join(d, b"link"))
        """.trimIndent()
        return runCatching {
            ProcessBuilder("python3", "-c", script, root.absolutePath)
                .redirectErrorStream(true).start().waitFor() == 0
        }.getOrDefault(false)
    }

    @Test
    fun `state marker write reports failure instead of swallowing it`() {
        val dir = folder.newFolder("env")
        assertTrue(writeStateMarker(dir, "plugin-runtime-created"))
        assertTrue(File(dir, "plugin-runtime-created").isFile)
        // An unwritable directory must report false so the caller fails the start
        // honestly; swallowing the error would rerun create on the next start.
        val locked = folder.newFolder("locked")
        assertTrue(locked.setWritable(false))
        try {
            assumeFalse("still writable (e.g. running as root)", locked.canWrite())
            assertFalse(writeStateMarker(locked, "plugin-runtime-created"))
        } finally {
            locked.setWritable(true)
        }
    }

    @Test
    fun `format bytes scales like people read it`() {
        assertEquals("0 KB", formatBytes(0))
        assertEquals("512 KB", formatBytes(512 * 1024))
        assertEquals("820 MB", formatBytes(820L * 1024 * 1024))
        assertEquals("12.4 GB", formatBytes((12.4 * 1024 * 1024 * 1024).toLong()))
        assertEquals("1.0 GB", formatBytes(1024L * 1024 * 1024))
    }
}
