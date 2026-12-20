package dev.zerotermux.environment.data

import dev.zerotermux.fullbackup.data.LinkTime
import dev.zerotermux.fullbackup.data.LinkTimes
import dev.zerotermux.runtime.ZtRootHost
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** `ztroot utimes` run for real on the host, fed by [LinkTimes.records]. */
class ZtRootUtimesTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun utimes(base: File, records: ByteArray): ZtRootHost.Result {
        val list = temporaryFolder.newFile()
        list.writeBytes(records)
        return ZtRootHost.run(listOf("utimes", base.path, list.path))
    }

    private fun linkSeconds(link: File): Long =
        Files.getLastModifiedTime(link.toPath(), LinkOption.NOFOLLOW_LINKS).toMillis() / 1000

    @Test
    fun setsTheTimeOfALinkAndLeavesItsTargetAlone() {
        val base = temporaryFolder.newFolder("tree")
        val target = File(base, "target").apply { writeText("x") }
        target.setLastModified(2_000_000_000_000L)
        val link = File(base, "link")
        ZtRootFixtures.symlink(link, "target")
        val result = utimes(base, LinkTimes.records(listOf(LinkTime("link", 1_650_000_000))))
        assertEquals(result.stderr, 0, result.exitCode)
        assertEquals("UTIMES 1\n", result.text)
        assertEquals(1_650_000_000L, linkSeconds(link))
        assertEquals(2_000_000_000L, target.lastModified() / 1000)
    }

    @Test
    fun appliesALinkInsideADirectoryAndDanglingLinks() {
        val base = temporaryFolder.newFolder("tree")
        val dir = File(base, "a b/c").apply { mkdirs() }
        val dangling = File(dir, "dangling")
        ZtRootFixtures.symlink(dangling, "/nowhere")
        val result = utimes(base, LinkTimes.records(listOf(LinkTime("a b/c/dangling", 86_400))))
        assertEquals(result.stderr, 0, result.exitCode)
        assertEquals(86_400L, linkSeconds(dangling))
    }

    @Test
    fun aLinkOnThePathNeverLeadsOutsideTheBase() {
        val outside = temporaryFolder.newFolder("outside")
        val victim = File(outside, "victim").apply { writeText("x") }
        victim.setLastModified(1_000_000_000_000L)
        val base = temporaryFolder.newFolder("tree")
        ZtRootFixtures.symlink(File(base, "escape"), outside.path)
        val result = utimes(base, LinkTimes.records(listOf(LinkTime("escape/victim", 5))))
        // The absolute target restarts at the base, where "victim" does not exist.
        assertEquals(1, result.exitCode)
        assertEquals("ENOENT", ZtRootFixtures.error(result.stderr).errno)
        assertEquals(1_000_000_000L, victim.lastModified() / 1000)
    }

    @Test
    fun aMissingEntryFailsWithTheFixedLine() {
        val base = temporaryFolder.newFolder("tree")
        val result = utimes(base, LinkTimes.records(listOf(LinkTime("gone", 5))))
        assertEquals(1, result.exitCode)
        val error = ZtRootFixtures.error(result.stderr)
        assertEquals("utimes", error.command)
        assertEquals("ENOENT", error.errno)
        assertEquals("gone", error.subject)
    }

    @Test
    fun anEmptyListSucceedsAndMalformedRecordsAreRefused() {
        val base = temporaryFolder.newFolder("tree")
        assertEquals("UTIMES 0\n", utimes(base, ByteArray(0)).text)
        // A time without its path, an absolute path and a time that is no number.
        val unfinished = utimes(base, "5\u0000".toByteArray())
        assertEquals("EINVAL", ZtRootFixtures.error(unfinished.stderr).errno)
        assertEquals("EINVAL", ZtRootFixtures.error(utimes(base, "5\u0000/etc\u0000".toByteArray()).stderr).errno)
        assertEquals("EINVAL", ZtRootFixtures.error(utimes(base, "x\u0000a\u0000".toByteArray()).stderr).errno)
    }

    @Test
    fun handlesManyRecordsWithUnusualNames() {
        val base = temporaryFolder.newFolder("tree")
        val names = listOf("it's", "new\nline", "файл-文件", "-x", "x".repeat(200)) + (1..300).map { "link$it" }
        names.forEach { ZtRootFixtures.symlink(File(base, it), "t") }
        val result = utimes(base, LinkTimes.records(names.map { LinkTime(it, 1_700_000_000) }))
        assertEquals(result.stderr, 0, result.exitCode)
        assertEquals("UTIMES ${names.size}\n", result.text)
        assertTrue(names.all { linkSeconds(File(base, it)) == 1_700_000_000L })
    }
}
