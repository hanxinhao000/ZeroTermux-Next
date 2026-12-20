package dev.zerotermux.environment.data

import dev.zerotermux.runtime.ZtRootHost
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** `ztroot relink` run for real on the host, fed by [ChrootHardlinks.encode]. */
class ZtRootRelinkTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun relink(bytes: ByteArray): ZtRootHost.Result {
        val list = temporaryFolder.newFile()
        list.writeBytes(bytes)
        return ZtRootHost.run(listOf("relink", list.path))
    }

    private fun relink(vararg operations: ChrootHardlinks.Operation) =
        relink(ChrootHardlinks.encode(operations.toList()))

    private fun link(backing: File, member: File) = ChrootHardlinks.Operation.Link(backing.toPath(), member.toPath())

    private fun remove(file: File) = ChrootHardlinks.Operation.Remove(file.toPath())

    private fun regular(file: File) = Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    @Test
    fun linksReplaceSymlinkMembersAndRemovalsClearTheMachinery() {
        val dir = temporaryFolder.newFolder("bin")
        val backing = File(dir, ".l2s.perl0001.0002").apply { writeText("perl") }
        val indirection = File(dir, ".l2s.perl0001")
        ZtRootFixtures.symlink(indirection, backing.path)
        val a = File(dir, "perl")
        val b = File(dir, "perl5.40")
        ZtRootFixtures.symlink(a, indirection.path)
        ZtRootFixtures.symlink(b, indirection.path)

        val result = relink(link(backing, a), link(backing, b), remove(backing), remove(indirection))

        assertEquals(result.stderr, 0, result.exitCode)
        assertEquals("RELINKED 2 2\n", result.text)
        assertTrue(regular(a) && regular(b))
        assertEquals("perl", a.readText())
        assertTrue(Files.isSameFile(a.toPath(), b.toPath()))
        assertEquals(2, ZtRootFixtures.nlink(a.toPath()))
        assertEquals(setOf("perl", "perl5.40"), dir.list()!!.toSet())
    }

    @Test
    fun aMemberThatIsMissingYetIsCreated() {
        val dir = temporaryFolder.newFolder("bin")
        val backing = File(dir, "data").apply { writeText("x") }
        val member = File(dir, "alias")
        assertEquals(0, relink(link(backing, member)).exitCode)
        assertTrue(Files.isSameFile(backing.toPath(), member.toPath()))
    }

    @Test
    fun runningTheSameLinkTwiceLeavesNoTemporaryFile() {
        val dir = temporaryFolder.newFolder("bin")
        val backing = File(dir, "data").apply { writeText("x") }
        val member = File(dir, "alias")
        assertEquals(0, relink(link(backing, member)).exitCode)
        assertEquals(0, relink(link(backing, member)).exitCode)
        assertEquals(setOf("data", "alias"), dir.list()!!.toSet())
        assertEquals(2, ZtRootFixtures.nlink(backing.toPath()))
    }

    @Test
    fun removingWhatIsAlreadyGoneIsFine() {
        val gone = File(temporaryFolder.root, "never-existed")
        val result = relink(remove(gone), remove(gone))
        assertEquals(result.stderr, 0, result.exitCode)
        assertEquals("RELINKED 0 2\n", result.text)
    }

    @Test
    fun aMissingBackingFileFailsAndLeavesTheMemberAlone() {
        val dir = temporaryFolder.newFolder("bin")
        val member = File(dir, "alias").apply { writeText("keep") }
        val result = relink(link(File(dir, "no-backing"), member))
        assertEquals(1, result.exitCode)
        val error = ZtRootFixtures.error(result.stderr)
        assertEquals("link", error.step)
        assertEquals("ENOENT", error.errno)
        assertEquals("keep", member.readText())
        assertEquals(setOf("alias"), dir.list()!!.toSet())
    }

    @Test
    fun stopsAtTheFirstFailureAndRunsNothingAfterIt() {
        val dir = temporaryFolder.newFolder("bin")
        val victim = File(dir, "victim").apply { writeText("x") }
        val result = relink(link(File(dir, "no-backing"), File(dir, "m")), remove(victim))
        assertEquals(1, result.exitCode)
        assertTrue(victim.exists())
    }

    @Test
    fun unusualPathsWork() {
        val dir = temporaryFolder.newFolder("with space")
        val backing = File(dir, "new\nline").apply { writeText("x") }
        val member = File(dir, "файл-🙂")
        assertEquals(0, relink(link(backing, member)).exitCode)
        assertTrue(Files.isSameFile(backing.toPath(), member.toPath()))
    }

    @Test
    fun relativePathsAndDamagedListsAreRefused() {
        val dir = temporaryFolder.newFolder("bin")
        val file = File(dir, "f").apply { writeText("x") }
        val relative = relink(ZtRootFixtures.nulList("R", "relative/path"))
        assertEquals("EINVAL", ZtRootFixtures.error(relative.stderr).errno)
        assertEquals("check-path", ZtRootFixtures.error(relative.stderr).step)
        for (bad in listOf(
            ZtRootFixtures.nulList("X", file.path),
            ZtRootFixtures.nulList("RR", file.path),
            ZtRootFixtures.nulList("L", file.path),
            ZtRootFixtures.nulList("R"),
            "R\u0000${file.path}".toByteArray(),
        )) {
            val result = relink(bad)
            assertEquals(1, result.exitCode)
            assertEquals("EINVAL", ZtRootFixtures.error(result.stderr).errno)
            assertEquals("parse-list", ZtRootFixtures.error(result.stderr).step)
        }
        assertTrue("nothing was removed", file.exists())
        assertFalse(File(dir.path, "f.ztroot-link").exists())
    }

    @Test
    fun anEmptyListAndAMissingListFileAreReportedPlainly() {
        assertEquals("RELINKED 0 0\n", relink(ByteArray(0)).text)
        val result = ZtRootHost.run(listOf("relink", File(temporaryFolder.root, "none").path))
        assertEquals("open-list", ZtRootFixtures.error(result.stderr).step)
        assertEquals(2, ZtRootHost.run(listOf("relink")).exitCode)
    }

    @Test
    fun aLeftoverTemporaryLinkFromAKilledRunIsReplaced() {
        val dir = temporaryFolder.newFolder("bin")
        val backing = File(dir, "data").apply { writeText("x") }
        val member = File(dir, "alias")
        File(dir, "alias.ztroot-link").writeText("stale")
        assertEquals(0, relink(link(backing, member)).exitCode)
        assertEquals(setOf("data", "alias"), dir.list()!!.toSet())
        assertTrue(Files.isSameFile(backing.toPath(), member.toPath()))
    }
}
