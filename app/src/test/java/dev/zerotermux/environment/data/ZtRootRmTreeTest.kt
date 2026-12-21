package dev.zerotermux.environment.data

import dev.zerotermux.runtime.ZtRootHost
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** `ztroot rm-tree` run for real on the host. */
class ZtRootRmTreeTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun remove(vararg args: String, environment: Map<String, String> = emptyMap()) =
        ZtRootHost.run(listOf("rm-tree") + args, environment = environment)

    private fun tree(): File {
        val root = temporaryFolder.newFolder("env")
        File(root, "a/b/c").mkdirs()
        File(root, "a/b/c/file").writeText("x")
        File(root, "a/top").writeText("y")
        File(root, "empty").mkdirs()
        return root
    }

    @Test
    fun removesTheWholeTreeAndCountsEntries() {
        val root = tree()
        val result = remove(root.path)
        assertEquals(result.stderr, 0, result.exitCode)
        assertFalse(root.exists())
        // a, a/b, a/b/c, a/b/c/file, a/top, empty, and the root itself.
        assertEquals("REMOVED 7\n", result.text)
        assertTrue("progress ends with the final count", result.stderr.contains("PROGRESS 7 0"))
    }

    @Test
    fun handlesNamesWithSpacesNewlinesAndUnicode() {
        val root = temporaryFolder.newFolder("env")
        File(root, "with space/new\nline").mkdirs()
        File(root, "with space/new\nline/файл-文件-🙂").writeText("x")
        File(root, "-rf").writeText("a dash name must not become an option")
        File(root, "x".repeat(255)).writeText("longest name")
        val result = remove(root.path)
        assertEquals(result.stderr, 0, result.exitCode)
        assertFalse(root.exists())
    }

    @Test
    fun neverFollowsASymlinkToAnotherDirectory() {
        val outside = temporaryFolder.newFolder("outside")
        File(outside, "precious").writeText("keep")
        val root = tree()
        ZtRootFixtures.symlink(File(root, "a/link"), outside.path)
        ZtRootFixtures.symlink(File(root, "dangling"), "/nonexistent/x")
        val result = remove(root.path)
        assertEquals(result.stderr, 0, result.exitCode)
        assertFalse(root.exists())
        assertEquals("keep", File(outside, "precious").readText())
    }

    @Test
    fun aSymlinkArgumentIsUnlinkedNotEntered() {
        val outside = temporaryFolder.newFolder("outside")
        File(outside, "precious").writeText("keep")
        val link = File(temporaryFolder.root, "link")
        ZtRootFixtures.symlink(link, outside.path)
        val result = remove(link.path)
        assertEquals(result.stderr, 0, result.exitCode)
        assertFalse(Files.exists(link.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertEquals("keep", File(outside, "precious").readText())
    }

    @Test
    fun removesSeveralPathsAndAcceptsATrailingSlash() {
        val first = tree()
        val second = temporaryFolder.newFile("single")
        val result = remove(first.path + "/", second.path)
        assertEquals(result.stderr, 0, result.exitCode)
        assertFalse(first.exists())
        assertFalse(second.exists())
    }

    @Test
    fun aMissingPathCountsAsRemoved() {
        val gone = File(temporaryFolder.root, "never-existed")
        val result = remove(gone.path)
        assertEquals(result.stderr, 0, result.exitCode)
        assertEquals("REMOVED 0\n", result.text)
    }

    @Test
    fun refusesRootRelativeAndOverlongPaths() {
        for (path in listOf("/", "//", "relative/path", "")) {
            val result = remove(path)
            assertEquals("path '$path'", 1, result.exitCode)
            val error = ZtRootFixtures.error(result.stderr)
            assertEquals("EINVAL", error.errno)
            assertEquals("check-path", error.step)
        }
        val long = remove("/" + "a".repeat(5000))
        assertEquals("ENAMETOOLONG", ZtRootFixtures.error(long.stderr).errno)
    }

    @Test
    fun withoutArgumentsItIsAUsageError() {
        assertEquals(2, remove().exitCode)
    }

    @Test
    fun theGuardRefusesBeforeAnythingIsRemoved() {
        val root = tree()
        val table = ZtRootFixtures.mountTable(temporaryFolder.root, "${root.canonicalPath}/a/b")
        val result = ZtRootHost.run(
            listOf("rm-tree", "--guard", root.path, root.path),
            environment = table,
        )
        assertEquals(1, result.exitCode)
        assertTrue(ZtRootFixtures.error(result.stderr).mountsRemain)
        assertTrue("nothing was removed", File(root, "a/b/c/file").isFile)
    }

    @Test
    fun theGuardPassesWhenTheMountIsElsewhere() {
        val root = tree()
        val table = ZtRootFixtures.mountTable(temporaryFolder.root, "/proc", "${root.canonicalPath}-other")
        val result = ZtRootHost.run(listOf("rm-tree", "--guard", root.path, root.path), environment = table)
        assertEquals(result.stderr, 0, result.exitCode)
        assertFalse(root.exists())
    }

    @Test
    fun aDirectoryItCannotEmptyFailsWithTheErrnoAndTheExactPath() {
        assumeFalse("root ignores directory permissions", ZtRootFixtures.isRoot)
        val root = tree()
        val locked = File(root, "a/b")
        Files.setPosixFilePermissions(locked.toPath(), PosixFilePermissions.fromString("r-x------"))
        try {
            val result = remove(root.path)
            assertEquals(1, result.exitCode)
            val error = ZtRootFixtures.error(result.stderr)
            assertEquals("EACCES", error.errno)
            assertTrue(error.subject.startsWith(root.path))
            assertEquals("the rest stays for a retry", true, File(root, "a/b").exists())
        } finally {
            Files.setPosixFilePermissions(locked.toPath(), PosixFilePermissions.fromString("rwx------"))
        }
    }

    @Test
    fun aRunAfterAFailureConverges() {
        val root = tree()
        assertEquals(0, remove(root.path).exitCode)
        val again = remove(root.path)
        assertEquals(0, again.exitCode)
        assertEquals("REMOVED 0\n", again.text)
    }

    @Test
    fun refusesTheRootOfAMountOnTheSameDevice() {
        // Only Linux compiles the mount-point check in; macOS has no mount table to consult.
        assumeTrue("the mount-point check is Linux only", ZtRootFixtures.isLinux)
        // A bind mount of the same filesystem keeps st_dev, so only the mount table gives it away.
        val root = tree()
        val table = ZtRootFixtures.mountTable(temporaryFolder.root, "${root.canonicalPath}/a/b")
        val result = remove(root.path, environment = table)
        assertEquals(1, result.exitCode)
        val error = ZtRootFixtures.error(result.stderr)
        assertEquals("mount-point", error.step)
        assertEquals("EBUSY", error.errno)
        assertTrue("what the mount shows is still there", File(root, "a/b/c/file").isFile)
    }

    @Test
    fun refusesAGivenPathThatIsAMountPoint() {
        // Only Linux compiles the mount-point check in; macOS has no mount table to consult.
        assumeTrue("the mount-point check is Linux only", ZtRootFixtures.isLinux)
        val root = tree()
        val table = ZtRootFixtures.mountTable(temporaryFolder.root, root.canonicalPath)
        val result = remove(root.path, environment = table)
        assertEquals(1, result.exitCode)
        assertEquals("mount-point", ZtRootFixtures.error(result.stderr).step)
        assertTrue(File(root, "a/b/c/file").isFile)
    }
}
