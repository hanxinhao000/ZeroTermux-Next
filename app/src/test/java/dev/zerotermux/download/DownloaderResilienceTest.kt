package dev.zerotermux.download

import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Harsh-network behavior: timeouts, mid-stream resets, the stall watchdog, tail splits. */
class DownloaderResilienceTest {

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

    @Test
    fun readTimeoutReconnectsAndResumesFromTheReceivedBytes() = runBlocking {
        val data = testContent(2 * 1024 * 1024, seed = 43)
        val server = site(data)
        // Only the first request stalls mid-body; the client read timeout drops it.
        server.stallRequestIndex = 1
        server.stallAfterBytes = 384L * 1024
        server.stallMs = 5_000L
        val downloader = testDownloader(
            listOf(server.site),
            readTimeoutMs = 400,
            retryBaseDelayMs = 50,
            retryMaxDelayMs = 200,
        )
        val target = targetFile()

        val result = withTimeout(20_000) {
            downloader.download(testRequestFor(data), target).await()
        }

        assertTrue(result is DownloadResult.Success)
        assertArrayEquals(data, target.readBytes())
        assertTrue("the stalled request must be retried", server.requests.size >= 2)
        assertTrue(
            "the retry must resume mid-file, not restart",
            server.requests.any { it.rangeStart > 0 && it.rangeStart < data.size },
        )
    }

    @Test
    fun connectionResetRetriesWithBackoffAndKeepsProgress() = runBlocking {
        val data = testContent(2 * 1024 * 1024, seed = 47)
        val server = site(data)
        // The first response is cut by a TCP reset after 512 KiB; the retry resumes.
        server.resetRequestIndex = 1
        server.resetAfterBytes = 512L * 1024
        val downloader = testDownloader(
            listOf(server.site),
            // The reset may surface only when the read timeout fires, so keep it short.
            readTimeoutMs = 1_000,
            retryBaseDelayMs = 50,
            retryMaxDelayMs = 200,
        )
        val target = targetFile()

        val result = withTimeout(20_000) {
            downloader.download(testRequestFor(data), target).await()
        }

        assertTrue(result is DownloadResult.Success)
        assertArrayEquals(data, target.readBytes())
        assertTrue(server.requests.size >= 2)
        assertTrue(server.requests.any { it.rangeStart > 0 })
    }

    @Test
    fun silentServerStopsThroughTheNoProgressWatchdog() = runBlocking {
        val data = testContent(2 * 1024 * 1024, seed = 53)
        val server = site(data) { responseDelayMs = 60_000L }
        val downloader = testDownloader(
            listOf(server.site),
            connectTimeoutMs = 500,
            readTimeoutMs = 400,
            retryBaseDelayMs = 50,
            retryMaxDelayMs = 200,
            noProgressTimeoutMs = 500,
            stallCheckIntervalMs = 100,
        )
        val target = targetFile()

        val result = withTimeout(15_000) {
            downloader.download(testRequestFor(data), target).await()
        }

        assertTrue(result is DownloadResult.NoProgress)
        val stalled = result as DownloadResult.NoProgress
        assertEquals(0L, stalled.downloadedBytes)
        assertTrue(stalled.message.contains("no bytes"))
    }

    @Test
    fun idleConnectionsSplitTheLargestRemainingSegment() = runBlocking {
        val data = testContent(4 * 1024 * 1024, seed = 59)
        // Four 1 MiB segments on two sites; only the request for offset 0 is slow, so the
        // other segments finish while it is still waiting and the tail splitter must cut
        // the stalled segment so idle workers can share it. The hook sits on both sites
        // because round-robin decides which one serves offset 0.
        val slowed = java.util.concurrent.atomic.AtomicBoolean(false)
        val slowHook: TestHttpServer.() -> Unit = {
            requestHook = { info ->
                if (info.hasRange && info.rangeStart == 0L && slowed.compareAndSet(false, true)) {
                    Thread.sleep(2_500)
                }
            }
        }
        val siteA = site(data, slowHook)
        val siteB = site(data, slowHook)
        val downloader = testDownloader(
            listOf(siteA.site, siteB.site),
            initialConnections = 8,
            speedCheckIntervalMs = 60_000,
        )
        val target = targetFile()

        val result = withTimeout(20_000) {
            downloader.download(testRequestFor(data), target).await()
        }

        assertTrue(result is DownloadResult.Success)
        assertArrayEquals(data, target.readBytes())
        val allRequests = siteA.requests + siteB.requests
        assertTrue(
            "a request must start inside the first segment, proving the split",
            allRequests.any { it.rangeStart in 1 until 1024 * 1024 },
        )
    }

    @Test
    fun midFileHolesResumeExactlyWhereTheStateStopped() = runBlocking {
        val data = testContent(4 * 1024 * 1024, seed = 67)
        val server = site(data)
        val downloader = testDownloader(
            listOf(server.site),
            initialConnections = 4,
            speedCheckIntervalMs = 60_000,
        )
        val target = targetFile()
        val partFile = File(target.parentFile, target.name + ".part")
        val stateFile = File(target.parentFile, target.name + ".part.json")

        // A leftover state claiming the first half is done must produce requests that
        // only cover the second half; the part file already holds the first half's bytes.
        partFile.writeBytes(
            data.copyOfRange(0, data.size / 2) + ByteArray(data.size / 2),
        )
        stateFile.writeText(
            """{"sha256":"${testSha256(data)}","size":${data.size},""" +
                """"segments":[{"s":0,"e":${data.size / 2},"d":${data.size / 2}},""" +
                """{"s":${data.size / 2},"e":${data.size},"d":0}]}""",
        )

        val result = withTimeout(20_000) {
            downloader.download(testRequestFor(data), target).await()
        }

        assertTrue(result is DownloadResult.Success)
        assertArrayEquals(data, target.readBytes())
        assertTrue(
            "resume must not re-fetch the covered half",
            server.bytesSent.get() < data.size,
        )
        assertTrue(
            "every resume request must start inside the hole",
            server.requests.all { it.rangeStart >= data.size / 2 },
        )
    }

    @Test
    fun aStreamRetryThatNeverPassesTheBestOffsetStops() = runBlocking {
        val data = testContent(2 * 1024 * 1024, seed = 71)
        // No Range support forces the single-stream fallback; every attempt
        // redelivers the same prefix and then stalls, so the best offset the
        // stream ever reached never advances and the watchdog must fire.
        val server = site(data) {
            ignoreRange = true
            stallAfterBytes = 256L * 1024
            stallMs = 60_000L
        }
        val downloader = testDownloader(
            listOf(server.site),
            readTimeoutMs = 400,
            retryBaseDelayMs = 50,
            retryMaxDelayMs = 200,
            noProgressTimeoutMs = 1_500,
            stallCheckIntervalMs = 100,
        )
        val target = targetFile()

        val result = withTimeout(20_000) {
            downloader.download(testRequestFor(data), target).await()
        }

        assertTrue(result is DownloadResult.NoProgress)
    }
}
