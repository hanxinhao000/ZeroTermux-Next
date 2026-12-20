package dev.zerotermux.environment.data

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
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

    @Test
    fun `home dir maps each runtime to its real guest home`() {
        val filesDir = folder.newFolder("files")
        fun env(id: Long, runtime: RuntimeKind) = LinuxEnvironment(
            id, Distribution.Other, runtime, 1_000_000_000L, EnvironmentStatus.Ready,
        )
        // Termux's home sits next to its unpacked prefix in the environment's own directory.
        File(filesDir, "environments/3/files/home").mkdirs()
        assertEquals(
            File(filesDir, "environments/3/files/home"),
            environmentHomeDir(filesDir, env(3, RuntimeKind.Termux), fakeRoot = true),
        )
        // A rootfs environment exposes /root; without fake root the guest's "/" is the rootfs.
        val rootfs = File(filesDir, "environments/5/rootfs").apply { mkdirs() }
        File(rootfs, "root").mkdirs()
        assertEquals(
            File(rootfs, "root"),
            environmentHomeDir(filesDir, env(5, RuntimeKind.PRoot), fakeRoot = true),
        )
        assertEquals(
            rootfs,
            environmentHomeDir(filesDir, env(5, RuntimeKind.PRoot), fakeRoot = false),
        )
        // Environments with no files on this device get no root, and nothing is created.
        assertNull(environmentHomeDir(filesDir, env(6, RuntimeKind.Avf), fakeRoot = true))
        assertNull(environmentHomeDir(filesDir, env(1, RuntimeKind.PRoot), fakeRoot = true))
        assertFalse(File(filesDir, "environments/1").exists())
        assertFalse(File(filesDir, "environments/6").exists())
    }

    @Test
    fun `announced roots track home presence`() {
        // The ids alone cannot see a home appear or vanish: queryRoots lists an
        // environment only while its home exists, so the announced set must too —
        // otherwise an open picker is never told a root came or went.
        fun env(id: Long) = LinuxEnvironment(
            id, Distribution.Other, RuntimeKind.PRoot, 1_000_000_000L, EnvironmentStatus.Ready,
        )
        val environments = listOf(env(1), env(2), env(3))
        val homes = mutableMapOf(1L to File("h1"), 3L to File("h3"))
        assertEquals(setOf(1L, 3L), announcedRootIds(environments) { homes[it.id] })
        homes[2] = File("h2")
        assertEquals(setOf(1L, 2L, 3L), announcedRootIds(environments) { homes[it.id] })
        homes.remove(3)
        assertEquals(setOf(1L, 2L), announcedRootIds(environments) { homes[it.id] })
    }

    @Test
    fun `root change notification tracks home presence`() {
        // announcedRootIds only helps if the watcher actually feeds it the home lookup;
        // comparing bare environment ids is the bug this replaced.
        val source = File(
            "src/main/java/dev/zerotermux/environment/data/EnvironmentDocumentsProvider.kt",
        ).readText()
        val notify = Regex(
            """private fun notifyIfRootSetChanged\((?<body>.*?)\n    \}""",
            RegexOption.DOT_MATCHES_ALL,
        ).find(source)?.groups?.get("body")?.value ?: error("notifyIfRootSetChanged not found")
        assertTrue(
            "notifyIfRootSetChanged must announce the home-aware root set",
            notify.contains("announcedRootIds(") && notify.contains("environmentHome("),
        )
    }

    @Test
    fun `move refuses a target inside the moved tree`() {
        // copyDocument rejects a target inside the source's own subtree up front;
        // moveDocument must name the same rule instead of relying on rename(2)'s bare
        // failure, which reports the source as not-found rather than the parent.
        val source = File(
            "src/main/java/dev/zerotermux/environment/data/EnvironmentDocumentsProvider.kt",
        ).readText()
        val move = Regex(
            """override fun moveDocument\((?<body>.*?)\n    \}""",
            RegexOption.DOT_MATCHES_ALL,
        ).find(source)?.groups?.get("body")?.value ?: error("moveDocument not found")
        assertTrue(
            "moveDocument must reject a target inside the moved tree like copyDocument does",
            move.contains("isInsideRoot("),
        )
    }

    @Test
    fun `onCreate leaves the backend to the first query`() {
        // Providers run before MainActivity can read the launch intent. Building the
        // backend in onCreate scanned and cleaned plugins even on a repair-mode cold
        // start; construction must wait for a real query or the app itself.
        val source = File(
            "src/main/java/dev/zerotermux/environment/data/EnvironmentDocumentsProvider.kt",
        ).readText()
        val onCreate = Regex(
            """override fun onCreate\(\): Boolean \{(?<body>.*?)\n    \}""",
            RegexOption.DOT_MATCHES_ALL,
        ).find(source)?.groups?.get("body")?.value ?: error("onCreate not found")
        assertFalse(
            "onCreate must not build the backend before the repair decision is known",
            onCreate.contains("EnvironmentListing") || onCreate.contains("environments()"),
        )
    }

    private fun symlink(link: File, target: File) {
        try {
            Files.createSymbolicLink(link.toPath(), target.toPath())
        } catch (e: Exception) {
            assumeNoException(e)
        }
    }
}
