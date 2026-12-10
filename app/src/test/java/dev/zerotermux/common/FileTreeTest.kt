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
    fun permissionlessTreeIsDeleted() {
        assumeTrue(
            "POSIX file attributes are required",
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
        )
        // Mode 000 still deletes: the owner bits are restored before the walk, which is
        // what lets a distro's read-only directories go.
        val sealed = File(root, "sealed").apply { mkdirs() }
        File(sealed, "inner.txt").writeText("stuck")
        File(root, "top.txt").writeText("y")
        Files.setPosixFilePermissions(sealed.toPath(), emptySet())
        try {
            assertTrue(deleteTree(root.toPath()))
            assertFalse(root.exists())
        } finally {
            // The delete may already have taken the sealed directory with it.
            if (sealed.isDirectory) {
                Files.setPosixFilePermissions(
                    sealed.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"),
                )
            }
        }
    }

    @Test
    fun sealedTreeIsDeleted() {
        assumeTrue(
            "POSIX file attributes are required",
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
        )
        File(root, "a/b").mkdirs()
        File(root, "a/b/file.txt").writeText("x")
        File(root, "top.txt").writeText("y")
        // The bits an installed plugin's seal leaves: read and execute, never write.
        sealTree(root)
        try {
            assertTrue(deleteTree(root.toPath()))
            assertFalse(root.exists())
        } finally {
            restorePermissions(root)
        }
    }

    @Test
    fun sealedTreeStillDoesNotFollowSymlinks() {
        assumeTrue(
            "POSIX file attributes are required",
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
        )
        val outside = temporaryFolder.newFolder("outside")
        val sentinel = File(outside, "keep.txt").apply { writeText("not ours") }
        File(root, "sub").mkdirs()
        File(root, "sub/inner.txt").writeText("x")
        // Sealed before the link exists, so chmod never reaches the link's target; sub is
        // reopened only for the link's creation and sealed again right after.
        sealTree(root)
        val sub = File(root, "sub").toPath()
        Files.setPosixFilePermissions(sub, PosixFilePermissions.fromString("rwxr-xr-x"))
        Files.createSymbolicLink(File(root, "sub/escape").toPath(), outside.toPath())
        Files.setPosixFilePermissions(sub, PosixFilePermissions.fromString("r-xr-xr-x"))
        try {
            assertTrue(deleteTree(root.toPath()))
            assertFalse(root.exists())
            assertTrue("the link's target must survive", sentinel.isFile)
        } finally {
            restorePermissions(root)
        }
    }

    /** Strips every write bit under [dir], the way installed plugin files are sealed. */
    private fun sealTree(dir: File) {
        dir.walkTopDown().forEach { entry ->
            Files.setPosixFilePermissions(
                entry.toPath(),
                PosixFilePermissions.fromString(if (entry.isDirectory) "r-xr-xr-x" else "r--r--r--"),
            )
        }
    }

    /** Reopens [dir] for the temporary folder's cleanup when a delete under test fails. */
    private fun restorePermissions(dir: File) {
        dir.walkBottomUp().forEach { entry ->
            runCatching {
                Files.setPosixFilePermissions(
                    entry.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"),
                )
            }
        }
    }
}
