package dev.zerotermux.download.data

import dev.zerotermux.download.TestHttpServer
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SiteSelector's contract: the fetched bytes on success, and the reason — http status,
 * exception type, size cap, scheme refusal — on every failure, so a losing or broken
 * site leaves a trace instead of a bare null.
 */
class SiteSelectorTest {

    private val servers = mutableListOf<TestHttpServer>()

    @After
    fun tearDown() {
        servers.forEach { it.stop() }
        servers.clear()
    }

    private fun server(
        content: ByteArray = "payload".toByteArray(),
        configure: TestHttpServer.() -> Unit = {},
    ): TestHttpServer = TestHttpServer(content)
        .apply(configure)
        .start()
        .also { servers += it }

    private fun selector(
        allowInsecureHttp: Boolean = true,
        maxContentBytes: Int = 1024,
        readTimeoutMs: Int = 5_000,
        maxTransientRetries: Int = 2,
        retryBaseDelayMs: Long = 10L,
    ) = SiteSelector(
        allowInsecureHttp = allowInsecureHttp,
        connectTimeoutMs = 5_000,
        readTimeoutMs = readTimeoutMs,
        maxContentBytes = maxContentBytes,
        maxTransientRetries = maxTransientRetries,
        retryBaseDelayMs = retryBaseDelayMs,
        dispatcher = Dispatchers.Unconfined,
    )

    @Test
    fun fetchedBytesComeBack() = runBlocking {
        val server = server("catalog-bytes".toByteArray())
        val result = selector().get(server.site, "catalog.json")
        assertTrue(result is SiteSelector.Fetch.Bytes)
        assertArrayEquals(
            "catalog-bytes".toByteArray(),
            (result as SiteSelector.Fetch.Bytes).data,
        )
    }

    @Test
    fun non200AnswersWithTheStatus() = runBlocking {
        val server = server { forcedStatus = 404 }
        assertEquals(
            SiteSelector.Fetch.Failed("http 404"),
            selector().get(server.site, "catalog.json"),
        )
    }

    @Test
    fun overCapBodyIsRefused() = runBlocking {
        val server = server(ByteArray(2048) { 'x'.code.toByte() })
        assertEquals(
            SiteSelector.Fetch.Failed("body exceeds 1024 bytes"),
            selector().get(server.site, "catalog.json"),
        )
    }

    @Test
    fun httpSiteIsRefusedWithoutInsecureOptIn() = runBlocking {
        val server = server()
        assertEquals(
            SiteSelector.Fetch.Failed("site url is not https"),
            selector(allowInsecureHttp = false).get(server.site, "catalog.json"),
        )
    }

    @Test
    fun unreachableSiteReportsTheExceptionType() = runBlocking {
        val server = server()
        val site = server.site
        server.stop()
        val result = selector().get(site, "catalog.json")
        assertEquals(
            SiteSelector.Fetch.Failed("ConnectException"),
            result,
        )
    }

    @Test
    fun truncatedBodyReportsAFailure() = runBlocking {
        // Content-Length promises 4096 bytes; the server cuts the stream at 128, so the
        // read dies mid-body instead of returning a short catalog.
        val server = server(ByteArray(4096) { 'y'.code.toByte() }) {
            disconnectAfterBytes = 128
        }
        val result = selector().get(server.site, "catalog.json")
        assertTrue(result is SiteSelector.Fetch.Failed)
        assertTrue((result as SiteSelector.Fetch.Failed).reason.isNotBlank())
    }

    @Test
    fun transientStatusesAreRetriedUntilSuccess() = runBlocking {
        for (status in listOf(408, 425, 429)) {
            val attempts = AtomicInteger(0)
            val server = server("ok-$status".toByteArray()) {
                statusResponder = {
                    if (attempts.incrementAndGet() == 1) status else null
                }
            }
            val result = selector().get(server.site, "catalog.json")
            assertTrue("expected Bytes for transient $status, got $result", result is SiteSelector.Fetch.Bytes)
            assertArrayEquals("ok-$status".toByteArray(), (result as SiteSelector.Fetch.Bytes).data)
            assertEquals(2, attempts.get())
        }
    }

    @Test
    fun transientRetriesExhaustedReportsStatus() = runBlocking {
        val attempts = AtomicInteger(0)
        val server = server {
            statusResponder = {
                attempts.incrementAndGet()
                408
            }
        }
        val result = selector(maxTransientRetries = 2, retryBaseDelayMs = 10L)
            .get(server.site, "catalog.json")
        assertEquals(SiteSelector.Fetch.Failed("http 408"), result)
        assertEquals(3, attempts.get())
    }

    @Test
    fun clientError404IsNotRetried() = runBlocking {
        val attempts = AtomicInteger(0)
        val server = server {
            statusResponder = {
                attempts.incrementAndGet()
                404
            }
        }
        val result = selector().get(server.site, "catalog.json")
        assertEquals(SiteSelector.Fetch.Failed("http 404"), result)
        assertEquals(1, attempts.get())
    }
}
