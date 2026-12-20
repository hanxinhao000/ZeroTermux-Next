package dev.zerotermux.environment.data

import dev.zerotermux.runtime.ZtRootHost
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** `ztroot guard --absent`, the teardown probe's second check. */
class ZtRootGuardAbsentTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun run(vararg args: String, mounts: Array<String> = emptyArray()) =
        ZtRootHost.run(
            listOf("guard") + args,
            environment = ZtRootFixtures.mountTable(temporaryFolder.root, *mounts),
        )

    @Test
    fun passesWhenThePathIsAbsentAndNothingIsMounted() {
        val root = temporaryFolder.newFolder("rootfs")
        assertEquals(0, run(root.path, "--absent", File(root, ".rurienv").path).exitCode)
    }

    @Test
    fun failsWhileTheTrackingFileExists() {
        val root = temporaryFolder.newFolder("rootfs")
        val tracking = File(root, ".rurienv").apply { writeText("x") }
        val result = run(root.path, "--absent", tracking.path)
        assertEquals(1, result.exitCode)
        val error = ZtRootFixtures.error(result.stderr)
        assertEquals("exists", error.step)
        assertEquals("EEXIST", error.errno)
        assertEquals(tracking.path, error.subject)
        assertFalse(error.mountsRemain)
    }

    @Test
    fun aDanglingSymlinkCountsAsPresent() {
        val link = File(temporaryFolder.root, "link")
        ZtRootFixtures.symlink(link, "/nonexistent")
        assertEquals(1, run("--absent", link.path).exitCode)
    }

    @Test
    fun theMountCheckComesFirstAndStillWorks() {
        val root = temporaryFolder.newFolder("rootfs")
        val result = run(root.path, "--absent", File(root, "x").path, mounts = arrayOf("${root.canonicalPath}/proc"))
        assertTrue(ZtRootFixtures.error(result.stderr).mountsRemain)
    }

    @Test
    fun anAbsentWithoutAPathIsAUsageError() {
        assertEquals(2, run("--absent").exitCode)
        assertEquals(2, ZtRootHost.run(listOf("guard")).exitCode)
    }
}
