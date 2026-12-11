package dev.zerotermux.environment.data

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentFailure
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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

    // region chrootTeardownCandidates

    private fun env(id: Long, status: EnvironmentStatus) = LinuxEnvironment(
        id = id,
        distribution = Distribution.Debian,
        runtime = RuntimeKind.Chroot,
        storage = "0 B",
        status = status,
    )

    @Test
    fun `foreground sweep only picks environments that cannot be live`() {
        // A force-stopped app leaves ruri's mounts in the mount-master namespace
        // with nothing left to run `ruri -U`; the foreground sweep undoes them.
        // But an environment that reads live — a session still attached, a start
        // in flight, a delete under way — owns its mounts: sweeping it would
        // kill a running container.
        val envs = listOf(
            env(1, EnvironmentStatus.Stopped),
            env(2, EnvironmentStatus.Failed),
            env(3, EnvironmentStatus.Ready),
            env(4, EnvironmentStatus.Running),
            env(5, EnvironmentStatus.Starting),
        )
        assertEquals(
            listOf(1L, 2L, 3L),
            chrootTeardownCandidates(envs, emptySet()).map { it.id },
        )
    }

    @Test
    fun `foreground sweep skips ids busy outside the status`() {
        // startingIds and deletingIds can lag the derived status; either way the
        // environment is not residue and must not be touched.
        val envs = listOf(env(1, EnvironmentStatus.Stopped), env(2, EnvironmentStatus.Stopped))
        assertEquals(
            listOf(1L),
            chrootTeardownCandidates(envs, setOf(2L)).map { it.id },
        )
    }

    // endregion

    // region prepareEnvironmentDelete

    @Test
    fun `delete preparation kills session processes before unmounting`() = runBlocking {
        // A container still inside mount_mountpoints is not yet chrooted, so ruri's
        // own process scan cannot find it: teardown must run only after every session
        // process is dead, or a mount can land after the probe verified empty.
        val order = mutableListOf<String>()
        val failure = prepareEnvironmentDelete(
            sessionIds = listOf(7L, 8L),
            closeSession = { id -> order += "close$id"; true },
            teardown = { order += "teardown"; true },
        )
        assertNull(failure)
        assertEquals(listOf("close7", "close8", "teardown"), order)
    }

    @Test
    fun `delete preparation stops at the first session that will not die`() = runBlocking {
        val calls = mutableListOf<String>()
        val failure = prepareEnvironmentDelete(
            sessionIds = listOf(7L, 8L),
            closeSession = { id -> calls += "close$id"; id != 7L },
            teardown = { calls += "teardown"; true },
        )
        assertEquals(EnvironmentFailure.Delete.Sessions, failure)
        assertEquals(listOf("close7"), calls)
    }

    @Test
    fun `delete preparation reports mounts when teardown fails`() = runBlocking {
        val failure = prepareEnvironmentDelete(
            sessionIds = listOf(7L),
            closeSession = { true },
            teardown = { false },
        )
        assertEquals(EnvironmentFailure.Delete.Mounts, failure)
    }

    // endregion
}
