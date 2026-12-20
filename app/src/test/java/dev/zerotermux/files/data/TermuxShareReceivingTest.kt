package dev.zerotermux.files.data

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.files.FileFailure
import dev.zerotermux.files.TermuxShareRequest
import java.io.ByteArrayInputStream
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TermuxShareReceivingTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val environment = LinuxEnvironment(
        id = 3, distribution = Distribution.Termux, runtime = RuntimeKind.Termux, status = EnvironmentStatus.Stopped,
    )

    private fun access(): Pair<File, TermuxFileAccess> {
        val files = temp.newFolder()
        File(files, "environments/3/home").mkdirs()
        File(files, "environments/3/usr").mkdirs()
        return files to TermuxFileAccess(files, environment, null)
    }

    private fun save(request: TermuxShareRequest, name: String, bytes: ByteArray? = null) = access().let { (files, access) ->
        val result = runBlocking {
            saveTermuxShare(files, access, request, name) { bytes?.let(::ByteArrayInputStream) }
        }
        Triple(result, access, files)
    }

    @Test
    fun `a stream is saved into downloads and the path is the guest one`() {
        val (result, access, _) = save(TermuxShareRequest.Stream("content://m/1", null), "a.bin", byteArrayOf(1, 2, 3))
        assertEquals(TermuxShareSave.Saved("/data/data/com.termux/files/home/downloads/a.bin"), result)
        assertEquals(listOf<Byte>(1, 2, 3), File(access.home, "downloads/a.bin").readBytes().toList())
    }

    @Test
    fun `text is saved as utf-8`() {
        val (result, access, _) = save(TermuxShareRequest.Text("héllo", null), "n.txt")
        assertTrue(result is TermuxShareSave.Saved)
        assertEquals("héllo", File(access.home, "downloads/n.txt").readText())
    }

    @Test
    fun `an existing file is replaced`() {
        val (files, access) = access()
        File(access.home, "downloads").mkdirs()
        File(access.home, "downloads/a.txt").writeText("old old old")
        runBlocking { saveTermuxShare(files, access, TermuxShareRequest.Text("new", null), "a.txt") { null } }
        assertEquals("new", File(access.home, "downloads/a.txt").readText())
    }

    @Test
    fun `an unreadable stream fails as not found and leaves nothing behind`() {
        val (result, access, _) = save(TermuxShareRequest.Stream("content://m/1", null), "a.bin", bytes = null)
        assertEquals(TermuxShareSave.Failed(FileFailure.NotFound), result)
        assertTrue(File(access.home, "downloads").list().orEmpty().none { it == "a.bin" })
    }

    @Test
    fun `a name with a slash or an empty name is refused`() {
        assertEquals(TermuxShareSave.Failed(FileFailure.InvalidName), save(TermuxShareRequest.Text("x", null), "a/b").first)
        assertEquals(TermuxShareSave.Failed(FileFailure.InvalidName), save(TermuxShareRequest.Text("x", null), "").first)
        assertEquals(TermuxShareSave.Failed(FileFailure.InvalidName), save(TermuxShareRequest.Text("x", null), "..").first)
    }

    @Test
    fun `an empty text still saves an empty file`() {
        val (result, access, _) = save(TermuxShareRequest.Text("", null), "e.txt")
        assertTrue(result is TermuxShareSave.Saved)
        assertEquals(0L, File(access.home, "downloads/e.txt").length())
    }

    private fun raw(uri: String, scheme: String?, path: String? = null, last: String? = null) =
        RawSharedStream(uri, scheme, path, last)

    @Test
    fun `a stream without a display name takes the intent title before the uri segment`() {
        val file = resolveSharedStream(raw("content://m/9", "content", last = "9"), emptyList(), { null }, 1, fallbackName = "Holiday")
        assertEquals("Holiday", file?.name)
        assertEquals("9", resolveSharedStream(raw("content://m/9", "content", last = "9"), emptyList(), { null }, 1, null)?.name)
    }

    @Test
    fun `the provider's display name wins over the title`() {
        val meta = QueriedStreamMeta("real.jpg", 5)
        assertEquals("real.jpg", resolveSharedStream(raw("content://m/9", "content"), emptyList(), { meta }, 1, "Holiday")?.name)
    }

    @Test
    fun `file uris outside the allowed roots and other schemes are not read`() {
        val root = temp.newFolder("allowed")
        assertEquals(null, resolveSharedStream(raw("file:///etc/hosts", "file", "/etc/hosts"), listOf(root.path), { null }, 1, null))
        assertEquals(null, resolveSharedStream(raw("ftp://x/y", "ftp"), emptyList(), { null }, 1, null))
        assertEquals(null, resolveSharedStream(raw("x", null), emptyList(), { null }, 1, null))
        val inside = File(root, "a.txt").apply { writeText("a") }
        assertEquals("a.txt", resolveSharedStream(raw(inside.toURI().toString(), "file", inside.path, "a.txt"), listOf(root.path), { null }, 1, null)?.name)
    }
}
