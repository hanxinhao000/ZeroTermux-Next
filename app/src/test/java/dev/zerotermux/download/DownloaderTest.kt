package dev.zerotermux.download

import dev.zerotermux.download.data.SiteSelector
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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

class DownloaderTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val sites = mutableListOf<FakeSite>()

    @After
    fun tearDown() {
        sites.forEach { it.stop() }
        sites.clear()
    }

    // region fake sites

    /**
     * One download site backed by a local [TestHttpServer]. The constructor knobs are
     * copied onto the server at [start]; tests needing per-request control use [server]
     * directly.
     */
    private class FakeSite(
        val data: ByteArray,
        var ignoreRange: Boolean = false,
        var alwaysFail: Boolean = false,
        var status: Int = 0,
        var failAfterBytesSent: Long = Long.MAX_VALUE,
        var responseDelayMs: Long = 0,
        var bytesPerSecond: Long = 0,
    ) {
        val server = TestHttpServer(data)
        lateinit var site: DownloadSite
            private set

        val requests get() = server.requestCount
        val bytesSent get() = server.bytesSent
        val peakConcurrent get() = server.peakConcurrent
        val rangedRequests get() = server.rangedRequests
        val plainRequests get() = server.plainRequests

        fun start(): FakeSite {
            server.ignoreRange = ignoreRange
            server.forcedStatus = status.takeIf { it > 0 } ?: if (alwaysFail) 500 else 0
            server.failAfterBytesSent = failAfterBytesSent
            server.responseDelayMs = responseDelayMs
            server.bytesPerSecond = bytesPerSecond
            server.start()
            site = server.site
            return this
        }

        fun stop() = server.stop()
    }

    private fun fakeSite(
        data: ByteArray,
        configure: FakeSite.() -> Unit = {},
    ): FakeSite {
        val site = FakeSite(data).apply(configure).start()
        sites += site
        return site
    }

    private fun content(size: Int, seed: Long) = testContent(size, seed)

    private fun sha256(data: ByteArray) = testSha256(data)

    private fun requestFor(data: ByteArray, path: String = "file.bin") =
        testRequestFor(data, path)

    private fun downloaderOf(
        siteList: List<FakeSite>,
        speedCheckIntervalMs: Long = 60_000,
        initialConnections: Int = 8,
        maxConnections: Int = 24,
        minSegmentBytes: Long = 1024L * 1024,
        connectTimeoutMs: Int = 10_000,
        readTimeoutMs: Int = 20_000,
        retryBaseDelayMs: Long = 1_000,
        retryMaxDelayMs: Long = 30_000,
        noProgressTimeoutMs: Long = 300_000,
        stallCheckIntervalMs: Long = 1_000,
        networkState: kotlinx.coroutines.flow.Flow<NetworkState>? = null,
        availableSpaceBytes: (File) -> Long = { it.usableSpace },
    ) = testDownloader(
        sites = siteList.map { it.site },
        speedCheckIntervalMs = speedCheckIntervalMs,
        initialConnections = initialConnections,
        maxConnections = maxConnections,
        minSegmentBytes = minSegmentBytes,
        connectTimeoutMs = connectTimeoutMs,
        readTimeoutMs = readTimeoutMs,
        retryBaseDelayMs = retryBaseDelayMs,
        retryMaxDelayMs = retryMaxDelayMs,
        noProgressTimeoutMs = noProgressTimeoutMs,
        stallCheckIntervalMs = stallCheckIntervalMs,
        networkState = networkState,
        availableSpaceBytes = availableSpaceBytes,
    )

    private fun targetFile(name: String = "download.bin") = File(temporaryFolder.root, name)

    // endregion

    @Test
    fun slowSmallFileIsNotSplitAcrossIdleConnections() = runBlocking {
        // A slow transfer leaves the other workers idle long enough for the tail split to
        // run; below the small-file threshold it must still keep the single connection.
        val data = content(1024 * 1024, seed = 8)
        val site = fakeSite(data) { bytesPerSecond = 512L * 1024 }
        val downloader = downloaderOf(listOf(site))
        val target = targetFile()

        val result = withTimeout(20_000) { downloader.download(requestFor(data), target).await() }

        assertTrue(result is DownloadResult.Success)
        assertArrayEquals(data, target.readBytes())
        assertEquals(1, site.requests.get())
    }

    @Test
    fun smallFileDownloadsOverOneConnection() = runBlocking {
        val data = content(1024 * 1024, seed = 7)
        val site = fakeSite(data)
        val downloader = downloaderOf(listOf(site))
        val target = targetFile()

        val result = downloader.download(requestFor(data), target).await()

        assertTrue(result is DownloadResult.Success)
        assertFalse((result as DownloadResult.Success).singleConnectionFallback)
        assertArrayEquals(data, target.readBytes())
        assertEquals(1, site.requests.get())
        assertEquals(1, site.rangedRequests.get())
        assertEquals(0, site.plainRequests.get())
        assertFalse(File(target.parentFile, target.name + ".part").exists())
        assertFalse(File(target.parentFile, target.name + ".part.json").exists())
    }

    @Test
    fun largeFileDownloadsInSegmentsAndVerifies() = runBlocking {
        val data = content(10 * 1024 * 1024, seed = 11)
        val siteA = fakeSite(data)
        val siteB = fakeSite(data)
        val downloader = downloaderOf(listOf(siteA, siteB))
        val target = targetFile()

        val result = downloader.download(requestFor(data), target).await()

        assertTrue(result is DownloadResult.Success)
        assertArrayEquals(data, target.readBytes())
        val ranged = siteA.rangedRequests.get() + siteB.rangedRequests.get()
        assertTrue("expected several range requests, got $ranged", ranged >= 10)
        assertTrue(siteA.peakConcurrent.get() + siteB.peakConcurrent.get() >= 2)
        assertFalse(File(target.parentFile, target.name + ".part").exists())
    }

    @Test
    fun connectionsGrowWithSpeedUpToTheCap() = runBlocking {
        val data = content(24 * 1024 * 1024, seed = 13)
        // Slow first bytes make throughput rise while connections establish; each
        // connection is then throttled to about 0.5 MB/s so a 1 MB segment takes
        // ~2 s — long enough for every growth step to be observed before segments drain.
        val siteA = fakeSite(data) {
            responseDelayMs = 250L
            bytesPerSecond = 512L * 1024
        }
        val siteB = fakeSite(data) {
            responseDelayMs = 250L
            bytesPerSecond = 512L * 1024
        }
        val downloader = downloaderOf(
            listOf(siteA, siteB),
            speedCheckIntervalMs = 100,
        )
        val target = targetFile()
        val session = downloader.download(requestFor(data), target)
        val maxConnections = AtomicInteger(0)
        val observed = launch {
            session.progress.collect { progress ->
                maxConnections.accumulateAndGet(progress.connectionCount) { a, b -> maxOf(a, b) }
            }
        }

        val result = withTimeout(30_000) { session.await() }
        observed.cancel()

        assertTrue(result is DownloadResult.Success)
        assertArrayEquals(data, target.readBytes())
        assertTrue(
            "connections should grow past 8, saw ${maxConnections.get()}",
            maxConnections.get() > 8,
        )
        assertTrue(
            "connections must not exceed 24, saw ${maxConnections.get()}",
            maxConnections.get() <= 24,
        )
        assertEquals(24, maxConnections.get())
    }

    @Test
    fun failingSiteIsSubstitutedByTheOther() = runBlocking {
        val data = content(10 * 1024 * 1024, seed = 17)
        // Site A dies after about a fifth of the file; site B serves everything.
        val siteA = fakeSite(data) { failAfterBytesSent = data.size / 5L }
        val siteB = fakeSite(data)
        val downloader = downloaderOf(listOf(siteA, siteB))
        val target = targetFile()

        val result = withTimeout(30_000) {
            downloader.download(requestFor(data), target).await()
        }

        assertTrue(result is DownloadResult.Success)
        assertArrayEquals(data, target.readBytes())
        assertTrue("site A should have served some bytes", siteA.bytesSent.get() > 0L)
        assertTrue(
            "site A should die near a fifth of the file, sent ${siteA.bytesSent.get()}",
            siteA.bytesSent.get() < data.size / 2L,
        )
        assertTrue(
            "site B should have covered the failure",
            siteB.bytesSent.get() > data.size / 2L,
        )
    }

    @Test
    fun aClientErrorFromOneSiteSwitchesToTheOther() = runBlocking {
        val data = content(4 * 1024 * 1024, seed = 53)
        // Site A answers every request with 404: it cannot serve this file, so
        // the download must move to site B instead of failing outright.
        val refusing = fakeSite(data) { status = 404 }
        val working = fakeSite(data)
        val downloader = downloaderOf(listOf(refusing, working))
        val target = targetFile()

        val result = withTimeout(30_000) {
            downloader.download(requestFor(data), target).await()
        }

        assertTrue(result is DownloadResult.Success)
        assertArrayEquals(data, target.readBytes())
        assertTrue("the refusing site must have been tried", refusing.requests.get() > 0)
        assertTrue(
            "the working site must have served the file",
            working.bytesSent.get() >= data.size.toLong(),
        )
    }

    @Test
    fun clientErrorsFromEverySiteFailTheDownload() = runBlocking {
        val data = content(2 * 1024 * 1024, seed = 59)
        val refusingA = fakeSite(data) { status = 404 }
        val refusingB = fakeSite(data) { status = 403 }
        val downloader = downloaderOf(listOf(refusingA, refusingB))
        val target = targetFile()

        val result = withTimeout(30_000) {
            downloader.download(requestFor(data), target).await()
        }

        assertTrue(result is DownloadResult.IoError)
        assertFalse(target.exists())
    }

    @Test
    fun requestTimeoutsFromEverySiteAreRetriedUntilOneServes() = runBlocking {
        val data = content(2 * 1024 * 1024, seed = 139)
        // Each site's first answer is a transient 408; the retried request gets a 206.
        // Before the fix both sites were refused permanently and the download failed.
        val siteA = fakeSite(data)
        val siteB = fakeSite(data)
        siteA.server.statusResponder = { info -> if (info.index == 1) 408 else null }
        siteB.server.statusResponder = { info -> if (info.index == 1) 408 else null }
        val downloader = downloaderOf(
            listOf(siteA, siteB),
            retryBaseDelayMs = 50,
            retryMaxDelayMs = 200,
        )
        val target = targetFile()

        val result = withTimeout(30_000) {
            downloader.download(requestFor(data), target).await()
        }

        assertTrue(result is DownloadResult.Success)
        assertArrayEquals(data, target.readBytes())
        assertTrue(
            "both sites must have been tried",
            siteA.requests.get() >= 1 && siteB.requests.get() >= 1,
        )
        assertTrue(
            "the 408 answers must have been retried",
            siteA.requests.get() + siteB.requests.get() >= 3,
        )
    }

    @Test
    fun clientErrorStillRefusesItsSiteWhileTransientOnesRetry() = runBlocking {
        val data = content(2 * 1024 * 1024, seed = 149)
        // The 404 site is definitively refused after one answer; the other site's
        // first 425 is transient and must be retried until it serves the file.
        val refusing = fakeSite(data) { status = 404 }
        val flaky = fakeSite(data)
        flaky.server.statusResponder = { info -> if (info.index == 1) 425 else null }
        val downloader = downloaderOf(
            listOf(refusing, flaky),
            retryBaseDelayMs = 50,
            retryMaxDelayMs = 200,
        )
        val target = targetFile()

        val result = withTimeout(30_000) {
            downloader.download(requestFor(data), target).await()
        }

        assertTrue(result is DownloadResult.Success)
        assertArrayEquals(data, target.readBytes())
        assertEquals("a refused site is not retried", 1, refusing.requests.get())
        assertTrue("the transient status must be retried", flaky.requests.get() >= 2)
    }

    @Test
    fun transientStatusesAreRetriedInTheStreamFallback() = runBlocking {
        val data = content(2 * 1024 * 1024, seed = 151)
        // No Range support forces the single-stream phase; each site's first plain
        // GET answers a transient status and the retried GET must still complete.
        val siteA = fakeSite(data) { ignoreRange = true }
        val siteB = fakeSite(data) { ignoreRange = true }
        val plainA = AtomicInteger(0)
        val plainB = AtomicInteger(0)
        siteA.server.statusResponder = { info ->
            if (!info.hasRange && plainA.incrementAndGet() == 1) 408 else null
        }
        siteB.server.statusResponder = { info ->
            if (!info.hasRange && plainB.incrementAndGet() == 1) 425 else null
        }
        val downloader = downloaderOf(
            listOf(siteA, siteB),
            retryBaseDelayMs = 50,
            retryMaxDelayMs = 200,
        )
        val target = targetFile()

        val result = withTimeout(30_000) {
            downloader.download(requestFor(data), target).await()
        }

        assertTrue(result is DownloadResult.Success)
        assertTrue((result as DownloadResult.Success).singleConnectionFallback)
        assertArrayEquals(data, target.readBytes())
    }

    @Test
    fun cancelledDownloadResumesFromSavedProgress() = runBlocking {
        val data = content(8 * 1024 * 1024, seed = 19)
        val siteA = fakeSite(data) { bytesPerSecond = 500L * 1024 }
        val siteB = fakeSite(data) { bytesPerSecond = 500L * 1024 }
        val downloader = downloaderOf(listOf(siteA, siteB))
        val request = requestFor(data)
        val target = targetFile()
        val partFile = File(target.parentFile, target.name + ".part")
        val stateFile = File(target.parentFile, target.name + ".part.json")

        val first = downloader.download(request, target)
        val lastProgress = AtomicLong(-1)
        val collecting = launch {
            first.progress.collect { lastProgress.set(it.downloadedBytes) }
        }
        withTimeout(30_000) {
            while (lastProgress.get() < data.size / 4L) delay(20)
        }
        first.cancel()
        val cancelled = withTimeout(30_000) { first.await() }
        collecting.cancel()

        assertTrue(cancelled is DownloadResult.Cancelled)
        assertTrue((cancelled as DownloadResult.Cancelled).downloadedBytes > 0L)
        assertTrue(partFile.isFile)
        assertTrue(stateFile.isFile)

        val sentBefore = siteA.bytesSent.get() + siteB.bytesSent.get()
        val second = downloader.download(request, target)
        val result = withTimeout(30_000) { second.await() }
        val sentAfter = siteA.bytesSent.get() + siteB.bytesSent.get()

        assertTrue(result is DownloadResult.Success)
        assertArrayEquals(data, target.readBytes())
        assertTrue(
            "resume should not re-fetch the whole file: ${sentAfter - sentBefore} of ${data.size}",
            sentAfter - sentBefore < data.size.toLong(),
        )
    }

    @Test
    fun checksumMismatchDeletesPartialFile() = runBlocking {
        val data = content(2 * 1024 * 1024, seed = 23)
        val site = fakeSite(data)
        val downloader = downloaderOf(listOf(site))
        val target = targetFile()
        val wrongHash = DownloadRequest(
            path = "file.bin",
            sha256 = "0".repeat(64),
            size = data.size.toLong(),
        )

        val result = downloader.download(wrongHash, target).await()

        assertTrue(result is DownloadResult.ChecksumMismatch)
        val mismatch = result as DownloadResult.ChecksumMismatch
        assertEquals("0".repeat(64), mismatch.expectedSha256)
        assertEquals(sha256(data), mismatch.actualSha256)
        assertFalse(target.exists())
        assertFalse(File(target.parentFile, target.name + ".part").exists())
        assertFalse(File(target.parentFile, target.name + ".part.json").exists())
    }

    @Test
    fun insufficientSpaceIsReportedBeforeAnyRequest() = runBlocking {
        val data = content(1024 * 1024, seed = 29)
        val site = fakeSite(data)
        val downloader = downloaderOf(listOf(site), availableSpaceBytes = { 0L })
        val target = targetFile()

        val result = downloader.download(requestFor(data), target).await()

        assertTrue(result is DownloadResult.InsufficientSpace)
        val space = result as DownloadResult.InsufficientSpace
        assertTrue(space.requiredBytes > space.availableBytes)
        assertEquals(0, site.requests.get())
    }

    @Test
    fun resumedDownloadNeedsSpaceOnlyForTheMissingPart() = runBlocking {
        val data = content(8 * 1024 * 1024, seed = 43)
        val site = fakeSite(data)
        val half = data.size / 2
        val target = targetFile()
        // A saved state covering the first half: resume only needs room for the
        // missing half plus the margin, not the whole file again.
        File(target.parentFile, target.name + ".part")
            .writeBytes(data.copyOfRange(0, half))
        File(target.parentFile, target.name + ".part.json").writeText(
            """{"sha256":"${sha256(data)}","size":${data.size},""" +
                """"segments":[{"s":0,"e":$half,"d":$half},""" +
                """{"s":$half,"e":${data.size},"d":0}]}""",
        )
        val downloader = downloaderOf(
            listOf(site),
            // Above remaining+margin (4 MiB + 16 MiB) but below size+margin.
            availableSpaceBytes = { 22L * 1024 * 1024 },
        )

        val result = withTimeout(30_000) {
            downloader.download(requestFor(data), target).await()
        }

        assertTrue(result is DownloadResult.Success)
        assertArrayEquals(data, target.readBytes())
        assertTrue(
            "resume must only fetch the missing half",
            site.bytesSent.get() < data.size.toLong(),
        )
    }

    @Test
    fun resumedDownloadProgressStartsAtTheCoveredBytes() = runBlocking {
        val data = content(8 * 1024 * 1024, seed = 47)
        val site = fakeSite(data) { bytesPerSecond = 512L * 1024 }
        val half = data.size / 2
        val target = targetFile()
        // Same saved state as the space check test: the first half is already
        // on disk, so progress must start there instead of at zero.
        File(target.parentFile, target.name + ".part")
            .writeBytes(data.copyOfRange(0, half))
        File(target.parentFile, target.name + ".part.json").writeText(
            """{"sha256":"${sha256(data)}","size":${data.size},""" +
                """"segments":[{"s":0,"e":$half,"d":$half},""" +
                """{"s":$half,"e":${data.size},"d":0}]}""",
        )
        val downloader = downloaderOf(listOf(site))

        val session = downloader.download(requestFor(data), target)
        val firstProgress = withTimeout(10_000) {
            session.progress.first { it.downloadedBytes > 0 }
        }

        assertTrue(
            "progress must include the resumed coverage, got ${firstProgress.downloadedBytes}",
            firstProgress.downloadedBytes >= half,
        )
        val result = withTimeout(30_000) { session.await() }
        assertTrue(result is DownloadResult.Success)
        assertArrayEquals(data, target.readBytes())
    }

    @Test
    fun serverWithoutRangeSupportFallsBackToSingleConnection() = runBlocking {
        val data = content(6 * 1024 * 1024, seed = 31)
        val siteA = fakeSite(data) { ignoreRange = true }
        val siteB = fakeSite(data) { ignoreRange = true }
        val downloader = downloaderOf(listOf(siteA, siteB))
        val target = targetFile()

        val result = withTimeout(30_000) {
            downloader.download(requestFor(data), target).await()
        }

        assertTrue(result is DownloadResult.Success)
        val success = result as DownloadResult.Success
        assertTrue(success.singleConnectionFallback)
        assertArrayEquals(data, target.readBytes())
        assertTrue(
            "the fallback must use a plain GET",
            siteA.plainRequests.get() + siteB.plainRequests.get() >= 1,
        )
    }

    @Test
    fun mismatchedPartStateIsIgnoredAndDownloadStartsOver() = runBlocking {
        val data = content(2 * 1024 * 1024, seed = 37)
        val site = fakeSite(data)
        val downloader = downloaderOf(listOf(site))
        val target = targetFile()
        // A leftover state file whose sha256 does not match the request must be ignored.
        File(target.parentFile, target.name + ".part").writeBytes(ByteArray(data.size / 2))
        File(target.parentFile, target.name + ".part.json").writeText(
            """{"sha256":"${"0".repeat(64)}","size":${data.size},""" +
                """"segments":[{"s":0,"e":${data.size},"d":${data.size / 2}}]}""",
        )

        val result = downloader.download(requestFor(data), target).await()

        assertTrue(result is DownloadResult.Success)
        assertArrayEquals(data, target.readBytes())
        assertTrue(
            "a mismatched state must trigger a full re-download",
            site.bytesSent.get() >= data.size.toLong(),
        )
    }

    @Test
    fun deadSitesStopAfterTheNoProgressWindow() = runBlocking {
        val data = content(5 * 1024 * 1024, seed = 41)
        val deadA = fakeSite(data).also { it.stop() }
        val deadB = fakeSite(data).also { it.stop() }
        val downloader = downloaderOf(
            listOf(deadA, deadB),
            connectTimeoutMs = 300,
            retryBaseDelayMs = 50,
            retryMaxDelayMs = 200,
            noProgressTimeoutMs = 400,
            stallCheckIntervalMs = 100,
        )
        val target = targetFile()

        val result = withTimeout(15_000) {
            downloader.download(requestFor(data), target).await()
        }

        assertTrue(result is DownloadResult.NoProgress)
        val stalled = result as DownloadResult.NoProgress
        assertEquals(0L, stalled.downloadedBytes)
        assertTrue(stalled.message.isNotBlank())
    }

    @Test
    fun cancelledSiteFetchDoesNotWaitOutTheTimeout() = runBlocking {
        // The server stalls before answering and the client timeouts are far longer than
        // the test is willing to wait, so only disconnecting the socket can end the fetch.
        val stalled = fakeSite("catalog".toByteArray()) {
            responseDelayMs = 120_000
        }
        val requested = CompletableDeferred<Unit>()
        stalled.server.requestHook = { requested.complete(Unit) }
        val selector = SiteSelector(
            allowInsecureHttp = true,
            connectTimeoutMs = 120_000,
            readTimeoutMs = 120_000,
        )

        val fetch = launch { selector.get(stalled.site, "catalog.json") }
        withTimeout(10_000) { requested.await() }
        fetch.cancel()
        // Before the fix the cancelled coroutine stayed parked in the socket read until
        // the read timeout; join only returns quickly when cancellation disconnects it.
        withTimeout(10_000) { fetch.join() }

        assertTrue(fetch.isCancelled)
    }

    @Test
    fun redirectHopsAreFollowedOneRequestAtATime() = runBlocking {
        val data = content(1024 * 1024, seed = 131)
        val site = fakeSite(data)
        site.server.redirectResponder = { info ->
            when (info.path) {
                "/file.bin" -> 302 to "/hop1"
                "/hop1" -> 302 to "/hop2"
                else -> null
            }
        }
        val downloader = downloaderOf(listOf(site))
        val target = targetFile()

        val result = withTimeout(30_000) {
            downloader.download(requestFor(data), target).await()
        }

        assertTrue(result is DownloadResult.Success)
        assertArrayEquals(data, target.readBytes())
        assertEquals(
            listOf("/file.bin", "/hop1", "/hop2"),
            site.server.requests.map { it.path },
        )
    }

    @Test
    fun redirectChainBeyondTheHopLimitFails() = runBlocking {
        val data = content(1024 * 1024, seed = 137)
        val site = fakeSite(data)
        site.server.redirectResponder = { info ->
            when (info.path) {
                "/file.bin" -> 302 to "/hop1"
                "/hop1" -> 302 to "/hop2"
                "/hop2" -> 302 to "/hop3"
                "/hop3" -> 302 to "/hop4"
                else -> null
            }
        }
        val downloader = downloaderOf(
            listOf(site),
            retryBaseDelayMs = 50,
            retryMaxDelayMs = 200,
            noProgressTimeoutMs = 3_000,
            stallCheckIntervalMs = 200,
        )
        val target = targetFile()

        val result = withTimeout(30_000) {
            downloader.download(requestFor(data), target).await()
        }

        // The manual hop cap is 3, so /hop4 must never be requested; the download
        // can then only end through the no-progress watchdog.
        assertTrue(result is DownloadResult.NoProgress)
        assertTrue(site.server.requests.none { it.path == "/hop4" })
    }
}
