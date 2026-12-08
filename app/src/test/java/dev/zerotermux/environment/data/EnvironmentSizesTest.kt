package dev.zerotermux.environment.data

import dev.zerotermux.environment.formatBytes
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
    fun `format bytes scales like people read it`() {
        assertEquals("0 KB", formatBytes(0))
        assertEquals("512 KB", formatBytes(512 * 1024))
        assertEquals("820 MB", formatBytes(820L * 1024 * 1024))
        assertEquals("12.4 GB", formatBytes((12.4 * 1024 * 1024 * 1024).toLong()))
        assertEquals("1.0 GB", formatBytes(1024L * 1024 * 1024))
    }
}
