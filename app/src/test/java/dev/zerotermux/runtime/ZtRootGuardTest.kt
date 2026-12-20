package dev.zerotermux.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ZtRootGuardTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun table(vararg mountPoints: String): Map<String, String> {
        val file = temporaryFolder.newFile()
        file.writeText(mountPoints.joinToString("") { "dev $it ext4 rw 0 0\n" })
        return mapOf("ZTROOT_MOUNTS_FILE" to file.path)
    }

    private fun guard(root: String, vararg mountPoints: String) =
        ZtRootHost.run(listOf("guard", root), environment = table(*mountPoints))

    @Test
    fun passesWhenNothingIsMountedThere() {
        val result = guard("/data/data/p/files/environments/1", "/proc", "/data/data/p/files/environments/10")
        assertEquals(0, result.exitCode)
    }

    @Test
    fun refusesAMountAtTheDirectoryItself() {
        val result = guard("/data/data/p/files/environments/1", "/data/data/p/files/environments/1")
        assertEquals(1, result.exitCode)
        assertTrue(ZtRootError.parse(result.stderr)!!.mountsRemain)
    }

    @Test
    fun refusesAMountBelowTheDirectory() {
        val result = guard("/data/data/p/files/environments/1", "/data/data/p/files/environments/1/rootfs/sdcard")
        assertTrue(ZtRootError.parse(result.stderr)!!.mountsRemain)
    }

    @Test
    fun refusesAnAliasSpellingOfTheDirectory() {
        val root = "/data/data/p/files/environments/1"
        assertEquals(1, guard(root, "/data/user/0/p/files/environments/1/rootfs/proc").exitCode)
        assertEquals(1, guard(root, "/data_mirror/data_ce/null/0/p/files/environments/1").exitCode)
    }

    @Test
    fun decodesTheKernelsOctalEscapes() {
        val result = guard("/data/data/p/a b/env", "/data/data/p/a\\040b/env/rootfs")
        assertEquals(1, result.exitCode)
    }

    @Test
    fun failsWhenTheTableCannotBeRead() {
        val result = ZtRootHost.run(
            listOf("guard", "/data/x/y"),
            environment = mapOf("ZTROOT_MOUNTS_FILE" to File(temporaryFolder.root, "none").path),
        )
        val error = ZtRootError.parse(result.stderr)!!
        assertEquals("read-mounts", error.step)
        assertEquals("ENOENT", error.errno)
    }

    @Test
    fun theGuardOptionRunsBeforeAnySubcommand() {
        val result = ZtRootHost.run(
            listOf("guard", "--guard", "/data/x/y/z", "/data/other/dir"),
            environment = table("/data/x/y/z/mnt"),
        )
        assertTrue(ZtRootError.parse(result.stderr)!!.mountsRemain)
        assertEquals("/data/x/y/z", ZtRootError.parse(result.stderr)!!.subject)
    }

    @Test
    fun usageErrorsExitWithTwo() {
        assertEquals(2, ZtRootHost.run(listOf("guard")).exitCode)
        assertEquals(2, ZtRootHost.run(listOf("no-such-command")).exitCode)
        assertEquals(2, ZtRootHost.run(emptyList()).exitCode)
        assertEquals(2, ZtRootHost.run(listOf("guard", "--guard")).exitCode)
    }
}
