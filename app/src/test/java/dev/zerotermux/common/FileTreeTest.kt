package dev.zerotermux.common

import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The shared tree delete's contract: links are removed as links — a link to a directory, a
 * self-referential loop and a link out of the tree all end with the target untouched — and the
 * result tells the caller whether anything survived.
 */
class FileTreeTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var root: File

    @Before
    fun setUp() {
        root = temporaryFolder.newFolder("tree")
    }

    private fun assumePosix() {
        assumeTrue(
            "symlinks need a POSIX filesystem",
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
        )
    }

    @Test
    fun deletesNestedFilesAndDirectories() {
        File(root, "a/b/c").mkdirs()
        File(root, "a/b/file.txt").writeText("x")
        File(root, "top.txt").writeText("y")
        assertTrue(deleteTree(root.toPath()))
        assertFalse(root.exists())
    }

    @Test
    fun missingRootCountsAsDeleted() {
        assertTrue(deleteTree(File(root, "absent").toPath()))
    }

    @Test
    fun symlinkedDirectoryIsRemovedNotFollowed() {
        assumePosix()
        val outside = temporaryFolder.newFolder("outside")
        val sentinel = File(outside, "keep.txt").apply { writeText("not ours") }
        File(root, "sub").mkdirs()
        Files.createSymbolicLink(File(root, "sub/escape").toPath(), outside.toPath())
        Files.createSymbolicLink(File(root, "link").toPath(), outside.toPath())

        assertTrue(deleteTree(root.toPath()))
        assertFalse(root.exists())
        assertTrue("the link's target must survive", sentinel.isFile)
    }

    @Test
    fun selfReferentialLinkTerminates() {
        assumePosix()
        File(root, "a/b").mkdirs()
        File(root, "a/b/file.txt").writeText("x")
        Files.createSymbolicLink(File(root, "a/loop").toPath(), root.toPath())
        Files.createSymbolicLink(File(root, "self").toPath(), root.toPath())

        assertTrue(deleteTree(root.toPath()))
        assertFalse(root.exists())
    }

    @Test
    fun undeletableContentReportsFalse() {
        assumeTrue(
            "POSIX file attributes are required",
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
        )
        val blocked = File(root, "blocked").apply { mkdirs() }
        File(blocked, "inner.txt").writeText("stuck")
        Files.setPosixFilePermissions(blocked.toPath(), emptySet())
        try {
            assertFalse(deleteTree(root.toPath()))
            assertTrue("the surviving tree must still be there", root.exists())
        } finally {
            Files.setPosixFilePermissions(
                blocked.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"),
            )
        }
    }
}
