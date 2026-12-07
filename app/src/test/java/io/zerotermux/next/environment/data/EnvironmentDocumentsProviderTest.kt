package io.zerotermux.next.environment.data

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EnvironmentDocumentsProviderTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `document id round trips`() {
        assertEquals("1:", documentIdFor(1, ""))
        assertEquals("12:a/b.txt", documentIdFor(12, "a/b.txt"))
        assertEquals(1L to "", parseDocumentId("1:"))
        assertEquals(12L to "a/b.txt", parseDocumentId("12:a/b.txt"))
    }

    @Test
    fun `document id keeps colons inside file names`() {
        // Only the first separator splits environment from path; ':' is a legal file name character.
        assertEquals(3L to "a:b.txt", parseDocumentId("3:a:b.txt"))
        assertEquals("3:a:b.txt", documentIdFor(3, "a:b.txt"))
    }

    @Test
    fun `parse rejects malformed document ids`() {
        assertNull(parseDocumentId(""))
        assertNull(parseDocumentId("1"))
        assertNull(parseDocumentId(":"))
        assertNull(parseDocumentId(":a"))
        assertNull(parseDocumentId("x:a"))
        assertNull(parseDocumentId("-1:a"))
        assertNull(parseDocumentId("1.5:a"))
    }

    @Test
    fun `child document id joins parent path and name`() {
        assertEquals("1:a.txt", childDocumentId(1, "", "a.txt"))
        assertEquals("1:dir/a.txt", childDocumentId(1, "dir", "a.txt"))
        assertEquals("1:dir/sub/a.txt", childDocumentId(1, "dir/sub", "a.txt"))
    }

    @Test
    fun `child document ids stay inside their environment`() {
        assertTrue(isChildDocumentId("1:", "1:a/b.txt"))
        assertTrue(isChildDocumentId("1:dir", "1:dir/sub/f"))
        assertFalse(isChildDocumentId("1:dir", "1:dir"))
        assertFalse(isChildDocumentId("1:dir", "1:dir2/f"))
        assertFalse(isChildDocumentId("1:", "2:a"))
        assertFalse(isChildDocumentId("bad", "1:a"))
        assertFalse(isChildDocumentId("1:a", "bad"))
    }

    @Test
    fun `resolve maps the home and paths inside the root`() {
        val root = folder.newFolder("env1")
        File(root, "dir").mkdir()
        File(root, "dir/file.txt").writeText("x")
        assertEquals(root, resolveDocumentPath(root, ""))
        assertEquals(File(root, "dir/file.txt"), resolveDocumentPath(root, "dir/file.txt"))
        // Missing files still resolve so createDocument can use them.
        assertEquals(File(root, "new.txt"), resolveDocumentPath(root, "new.txt"))
        assertEquals(File(root, "new/dir/f"), resolveDocumentPath(root, "new/dir/f"))
    }

    @Test
    fun `resolve rejects malformed and escaping paths`() {
        val root = folder.newFolder("env1")
        listOf("..", "../x", "a/../b", "a//b", "/abs", "a/", "./a", "a/./b", "a/b/..").forEach {
            assertNull("'$it' must be rejected", resolveDocumentPath(root, it))
        }
    }

    @Test
    fun `resolve rejects paths through symlinks leaving the root`() {
        val root = folder.newFolder("env1")
        val outside = folder.newFolder("outside")
        File(outside, "secret.txt").writeText("x")
        symlink(File(root, "link"), outside)
        assertNull(resolveDocumentPath(root, "link"))
        assertNull(resolveDocumentPath(root, "link/secret.txt"))
        assertNull(resolveDocumentPath(root, "link/deep/file"))
    }

    @Test
    fun `resolve follows symlinks that stay inside the root`() {
        val root = folder.newFolder("env1")
        val real = File(root, "real")
        real.mkdir()
        File(real, "f.txt").writeText("x")
        symlink(File(root, "link"), real)
        assertEquals(File(root, "link/f.txt"), resolveDocumentPath(root, "link/f.txt"))
    }

    @Test
    fun `resolve rejects a symlinked directory whose target leaves the root`() {
        val root = folder.newFolder("env1")
        val mid = File(root, "mid")
        mid.mkdir()
        val outside = folder.newFolder("outside")
        symlink(File(mid, "escape"), outside)
        assertNull(resolveDocumentPath(root, "mid/escape/secret.txt"))
    }

    @Test
    fun `is inside root compares canonical paths`() {
        val root = folder.newFolder("env1")
        val inside = File(root, "a").apply { mkdir() }
        val outside = folder.newFolder("outside")
        assertTrue(isInsideRoot(root, inside))
        assertTrue(isInsideRoot(root, root))
        assertFalse(isInsideRoot(root, outside))
        assertFalse(isInsideRoot(root, File(root, "missing/../../outside")))
    }

    private fun symlink(link: File, target: File) {
        try {
            Files.createSymbolicLink(link.toPath(), target.toPath())
        } catch (e: Exception) {
            assumeNoException(e)
        }
    }
}
