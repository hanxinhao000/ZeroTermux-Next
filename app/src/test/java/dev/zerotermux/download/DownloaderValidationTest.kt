package dev.zerotermux.download

import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Every response is validated before a byte reaches the .part file. */
class DownloaderValidationTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val servers = mutableListOf<TestHttpServer>()

    @After
    fun tearDown() {
        servers.forEach { it.stop() }
        servers.clear()
    }

    private fun site(
        data: ByteArray,
        configure: TestHttpServer.() -> Unit = {},
    ): TestHttpServer {
        val server = TestHttpServer(data).apply(configure).start()
        servers += server
        return server
    }

    private fun targetFile(name: String = "download.bin") = File(temporaryFolder.root, name)

    /** A fast-failing downloader for validation cases: retries are cheap, the watchdog is quick. */
    private fun impatientDownloader(site: DownloadSite) = testDownloader(
        listOf(site),
        connectTimeoutMs = 500,
        readTimeoutMs = 2_000,
        retryBaseDelayMs = 50,
        retryMaxDelayMs = 200,
        noProgressTimeoutMs = 500,
        stallCheckIntervalMs = 100,
    )

    private fun assertPartFileUntouched(target: File, size: Int) {
        val partFile = File(target.parentFile, target.name + ".part")
        assertTrue(partFile.isFile)
        // The file was preallocated but no response ever wrote into it.
        assertTrue(partFile.readBytes().all { it == 0.toByte() })
        assertEquals(size.toLong(), partFile.length())
    }

    @Test
    fun htmlResponseIsRejectedWithoutWritingToThePartFile() = runBlocking {
        val data = testContent(2 * 1024 * 1024, seed = 79)
        val server = site(data) { htmlBody = true }
        val downloader = impatientDownloader(server.site)
        val target = targetFile()

        val result = withTimeout(15_000) {
            downloader.download(testRequestFor(data), target).await()
        }

        // The web page can never satisfy the request; retries stop at the watchdog.
        assertTrue(result is DownloadResult.NoProgress)
        assertPartFileUntouched(target, data.size)
        assertFalse(target.exists())
    }

    @Test
    fun mismatchedContentRangeIsRejectedWithoutWriting() = runBlocking {
        val data = testContent(2 * 1024 * 1024, seed = 83)
        val server = site(data) { wrongContentRange = true }
        val downloader = impatientDownloader(server.site)
        val target = targetFile()

        val result = withTimeout(15_000) {
            downloader.download(testRequestFor(data), target).await()
        }

        assertTrue(result is DownloadResult.NoProgress)
        assertPartFileUntouched(target, data.size)
        assertFalse(target.exists())
    }

    @Test
    fun wrongContentLengthOnARangeIsRejectedWithoutWriting() = runBlocking {
        val data = testContent(2 * 1024 * 1024, seed = 89)
        val server = site(data) { wrongContentLength = true }
        val downloader = impatientDownloader(server.site)
        val target = targetFile()

        val result = withTimeout(15_000) {
            downloader.download(testRequestFor(data), target).await()
        }

        assertTrue(result is DownloadResult.NoProgress)
        assertPartFileUntouched(target, data.size)
        assertFalse(target.exists())
    }

    @Test
    fun permanentHttpStatusFailsTheDownloadImmediately() = runBlocking {
        val data = testContent(2 * 1024 * 1024, seed = 97)
        val server = site(data) { forcedStatus = 404 }
        val downloader = testDownloader(
            listOf(server.site),
            retryBaseDelayMs = 50,
            retryMaxDelayMs = 200,
        )
        val target = targetFile()

        val result = withTimeout(15_000) {
            downloader.download(testRequestFor(data), target).await()
        }

        assertTrue(result is DownloadResult.IoError)
        assertTrue((result as DownloadResult.IoError).message.contains("404"))
        // Permanent failures are not retried: only the initial wave of requests ran.
        assertTrue(
            "a 404 must not be retried, saw ${server.requests.size} requests",
            server.requests.size <= 16,
        )
    }

    @Test
    fun requestsDeclareTheIdentityEncoding() = runBlocking {
        val data = testContent(1024 * 1024, seed = 101)
        val server = site(data)
        val downloader = testDownloader(listOf(server.site))
        val target = targetFile()

        val result = withTimeout(15_000) {
            downloader.download(testRequestFor(data), target).await()
        }

        assertTrue(result is DownloadResult.Success)
        assertTrue(server.requests.isNotEmpty())
        assertTrue(
            "every request must pin Accept-Encoding to identity, saw " +
                server.requests.map { it.acceptEncoding },
            server.requests.all { it.acceptEncoding == "identity" },
        )
    }

    @Test
    fun aCompressingMirrorCannotBreakTheDeclaredLength() = runBlocking {
        val data = testContent(1024 * 1024, seed = 103)
        // No Range support forces the single-stream path, whose Content-Length
        // check cannot survive a transparently decompressed body.
        val server = site(data) {
            ignoreRange = true
            gzipWithoutIdentity = true
        }
        val downloader = impatientDownloader(server.site)
        val target = targetFile()

        val result = withTimeout(15_000) {
            downloader.download(testRequestFor(data), target).await()
        }

        assertTrue(result is DownloadResult.Success)
        assertArrayEquals(data, target.readBytes())
    }
}
