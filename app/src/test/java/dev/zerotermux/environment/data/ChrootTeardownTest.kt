package dev.zerotermux.environment.data

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The delete-time mount check: an unreadable /proc/mounts must refuse, never read as empty. */
class ChrootTeardownTest {

    private val rootfs = "/data/data/dev.zerotermux/files/environments/4/rootfs"

    @Test
    fun `unreadable mounts refuse the delete`() {
        // The old getOrDefault("") made a failed read indistinguishable from "no mounts",
        // letting rm -rf follow a leftover bind mount into the host's files.
        assertFalse(mountsAllowDelete(rootfs, null))
    }

    @Test
    fun `mounts under the rootfs refuse the delete`() {
        val mounts = """
            /dev/block/dm-4 / ext4 ro,relatime 0 0
            tmpfs $rootfs/proc tmpfs rw,relatime 0 0
        """.trimIndent()
        assertFalse(mountsAllowDelete(rootfs, mounts))
    }

    @Test
    fun `unrelated or absent mounts allow the delete`() {
        val mounts = """
            /dev/block/dm-4 / ext4 ro,relatime 0 0
            tmpfs /mnt/androidwritable tmpfs rw,relatime 0 0
        """.trimIndent()
        assertTrue(mountsAllowDelete(rootfs, mounts))
        assertTrue(mountsAllowDelete(rootfs, ""))
    }

    @Test
    fun `mounts under the whole environment directory refuse the su delete`() {
        // A switched-runtime environment deletes through su rm -rf; the check covers the
        // entire directory, not only rootfs/, because rm -rf reaches everything inside it.
        val envDir = "/data/data/dev.zerotermux/files/environments/4"
        val atEnvDir = "tmpfs $envDir tmpfs rw,relatime 0 0"
        val underEnvDir = "tmpfs $envDir/download tmpfs rw,relatime 0 0"
        val otherEnv = "tmpfs /data/data/dev.zerotermux/files/environments/5/rootfs/proc tmpfs rw,relatime 0 0"
        assertFalse(mountsAllowDelete(envDir, atEnvDir))
        assertFalse(mountsAllowDelete(envDir, underEnvDir))
        assertTrue(mountsAllowDelete(envDir, otherEnv))
        // The old rootfs-scoped check missed exactly this: a mount beside rootfs/ but
        // still inside the directory su rm -rf removes.
        assertTrue(mountsAllowDelete("$envDir/rootfs", underEnvDir))
    }

    @Test
    fun `missing mounts file reads as null not empty`() {
        assertNull(procMounts(File("/definitely/missing/proc-mounts")))
    }
}
