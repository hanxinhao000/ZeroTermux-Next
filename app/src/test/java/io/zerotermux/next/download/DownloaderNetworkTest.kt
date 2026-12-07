package io.zerotermux.next.download

import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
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
            noProgressTimeoutMs = 800,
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
        delay(300) // let in-flight requests die and workers park
        val requestsWhenOffline = server.requests.size
        delay(300)
        assertEquals(
            "no new request may be issued while offline",
            requestsWhenOffline,
            server.requests.size,
        )
        // Total offline time exceeds noProgressTimeoutMs; only the pause semantics
        // keep this from ending in NoProgress.
        delay(900)
        network.value = NetworkState(available = true, networkId = "wifi")

        val result = withTimeout(20_000) { session.await() }

        assertTrue(result is DownloadResult.Success)
        assertArrayEquals(data, target.readBytes())
        assertFalse(partFile.exists())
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
        delay(150)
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
}
