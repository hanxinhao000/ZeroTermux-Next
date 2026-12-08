package dev.zerotermux.download

import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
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

/** The no-progress window the offline test must outlast; kept in one place. */
private const val NO_PROGRESS_TIMEOUT_MS = 800L

/** Pause/resume driven by the caller-provided [NetworkState] flow. */
class DownloaderNetworkTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val servers = mutableListOf<TestHttpServer>()

    @After
    fun tearDown() {
        servers.forEach { it.stop() }
        servers.clear()
    }

    private fun site(data: ByteArray): TestHttpServer {
        val server = TestHttpServer(data).start()
        servers += server
        return server
    }

    private fun targetFile(name: String = "download.bin") = File(temporaryFolder.root, name)

    /**
     * Returns once the server has seen no new request for a quiet stretch, meaning every
     * worker that was mid-flight has finished and the rest are parked. Bounded so a
     * downloader that keeps issuing requests fails loudly instead of hanging.
     */
    private suspend fun awaitRequestQuiescence(server: TestHttpServer) {
        var last = -1
        var quietPolls = 0
        repeat(200) {
            val now = server.requests.size
            quietPolls = if (now == last) quietPolls + 1 else 0
            last = now
            if (quietPolls >= 6) return // ~300 ms without a new request
            delay(50)
        }
        throw AssertionError("requests kept arriving; workers never parked")
    }

    @Test
    fun downloadPausesWhileOfflineAndResumesWithoutLosingProgress() = runBlocking {
        val data = testContent(3 * 1024 * 1024, seed = 71)
        val server = site(data).apply { bytesPerSecond = 1024L * 1024 }
        val network = MutableStateFlow(NetworkState(available = true, networkId = "wifi"))
        val downloader = testDownloader(
            listOf(server.site),
            networkState = network,
            readTimeoutMs = 2_000,
            retryBaseDelayMs = 50,
            retryMaxDelayMs = 200,
            noProgressTimeoutMs = NO_PROGRESS_TIMEOUT_MS,
            stallCheckIntervalMs = 100,
        )
        val target = targetFile()
        val partFile = File(target.parentFile, target.name + ".part")

        val session = downloader.download(testRequestFor(data), target)
        // Wait until bytes are actually flowing, then cut the network for longer than
        // the no-progress window: the watchdog must not count offline time.
        withTimeout(10_000) {
            while (server.bytesSent.get() < 256 * 1024) delay(20)
        }
        network.value = NetworkState(available = false, networkId = "wifi")
        // Workers park asynchronously once they notice the outage; wait for the request
        // stream to go quiet instead of guessing a fixed delay.
        awaitRequestQuiescence(server)
        val requestsWhenOffline = server.requests.size
        // Stay offline for twice the no-progress window and keep watching: the pause
        // must neither fail the download nor let a worker slip a request through.
        val offlineDeadline = System.currentTimeMillis() + 2 * NO_PROGRESS_TIMEOUT_MS
        while (System.currentTimeMillis() < offlineDeadline) {
            delay(50)
            assertEquals(
                "no new request may be issued while offline",
                requestsWhenOffline,
                server.requests.size,
            )
        }
        network.value = NetworkState(available = true, networkId = "wifi")

        val result = withTimeout(20_000) { session.await() }

        assertTrue(result is DownloadResult.Success)
        assertArrayEquals(data, target.readBytes())
        assertFalse(partFile.exists())
    }

    @Test
    fun cancelWhileOfflineStopsWithoutWaitingForTheNetwork() = runBlocking {
        val data = testContent(3 * 1024 * 1024, seed = 83)
        val server = site(data).apply { bytesPerSecond = 1024L * 1024 }
        val network = MutableStateFlow(NetworkState(available = true, networkId = "wifi"))
        val downloader = testDownloader(
            listOf(server.site),
            networkState = network,
            readTimeoutMs = 2_000,
            retryBaseDelayMs = 50,
            retryMaxDelayMs = 200,
            noProgressTimeoutMs = NO_PROGRESS_TIMEOUT_MS,
            stallCheckIntervalMs = 100,
        )
        val target = targetFile()

        val session = downloader.download(testRequestFor(data), target)
        withTimeout(10_000) {
            while (server.bytesSent.get() < 256 * 1024) delay(20)
        }
        network.value = NetworkState(available = false, networkId = "wifi")
        awaitRequestQuiescence(server)
        // Workers are parked in awaitNetwork; before the fix a cancel could not reach them
        // and await() only returned once the network came back.
        session.cancel()

        val result = withTimeout(10_000) { session.await() }

        assertTrue(result is DownloadResult.Cancelled)
    }

    @Test
    fun networkIdChangeRebuildsConnectionsWithoutWaitingOutTheBackoff() = runBlocking {
        val data = testContent(4 * 1024 * 1024, seed = 73)
        val server = site(data).apply { bytesPerSecond = 512L * 1024 }
        val network = MutableStateFlow(NetworkState(available = true, networkId = "wifi"))
        val downloader = testDownloader(
            listOf(server.site),
            networkState = network,
            // A backoff this long would blow the test timeout if the epoch change did
            // not abort it, so finishing quickly proves connections were rebuilt at once.
            // The short read timeout bounds how long a killed connection can linger.
            readTimeoutMs = 1_000,
            retryBaseDelayMs = 30_000,
            retryMaxDelayMs = 30_000,
            speedCheckIntervalMs = 60_000,
        )
        val target = targetFile()

        val session = downloader.download(testRequestFor(data), target)
        withTimeout(10_000) {
            while (server.requests.size < 4) delay(20)
        }
        val requestsBeforeSwitch = server.requests.size
        network.value = NetworkState(available = true, networkId = "cell")

        val result = withTimeout(15_000) { session.await() }

        assertTrue(result is DownloadResult.Success)
        assertArrayEquals(data, target.readBytes())
        assertTrue(
            "the network change must force fresh connections",
            server.requests.size > requestsBeforeSwitch,
        )
    }

    @Test
    fun repeatedSameNetworkIdDoesNotRebuildConnections() = runBlocking {
        val data = testContent(3 * 1024 * 1024, seed = 79)
        val server = site(data).apply { bytesPerSecond = 768L * 1024 }
        // A healthy monitor republishes the same id on every capabilities callback;
        // the downloader must treat those as the same network, not a switch. A plain
        // flow is used because MutableStateFlow conflates equal values.
        val network = flow {
            while (true) {
                emit(NetworkState(available = true, networkId = "wifi"))
                delay(120)
            }
        }
        val downloader = testDownloader(
            listOf(server.site),
            networkState = network,
            speedCheckIntervalMs = 60_000,
        )
        val target = targetFile()

        val session = downloader.download(testRequestFor(data), target)
        withTimeout(10_000) {
            while (server.requests.isEmpty()) delay(20)
        }
        delay(400)
        val requestsBefore = server.requests.size
        // Several identical emissions land inside this window.
        delay(1_000)

        val result = withTimeout(20_000) { session.await() }

        assertTrue(result is DownloadResult.Success)
        assertArrayEquals(data, target.readBytes())
        assertEquals(
            "an unchanged networkId must not force fresh connections",
            requestsBefore,
            server.requests.size,
        )
    }
}
