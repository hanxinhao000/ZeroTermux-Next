package dev.zerotermux.ai.data

import com.sun.net.httpserver.HttpServer
import dev.zerotermux.ai.AiFailure
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * [AiHttp] itself against a fake server: the response body is bounded and the whole
 * request has a total deadline, not just a per-read socket timeout.
 */
class AiHttpTest {

    private lateinit var server: HttpServer
    private var responder: () -> Pair<Int, String> = { 404 to "{}" }

    private val address get() = "http://127.0.0.1:${server.address.port}"

    private fun request(path: String = "/") = AiHttpCall("GET", address + path, emptyList(), null)

    @Before
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            if (exchange.requestURI.path == "/dribble") {
                // One byte every DRIBBLE_INTERVAL_MS, well inside any per-read timeout:
                // only a total deadline can end this response.
                exchange.sendResponseHeaders(200, 0)
                val out = exchange.responseBody
                try {
                    // The dribble ends by the wall clock, not by a count of sleeps: the JDK's
                    // disconnect() cannot cut a chunked read short (its close() waits for the
                    // lock the blocked reader keeps), so the call only returns once this
                    // handler ends, and a count of sleeps stretches with machine load.
                    val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DRIBBLE_MS)
                    while (System.nanoTime() < end) {
                        out.write(DRIBBLE_BYTE)
                        out.flush()
                        Thread.sleep(DRIBBLE_INTERVAL_MS)
                    }
                } catch (e: Exception) {
                    // The client hung up at its deadline; the dribble ends with it.
                } finally {
                    runCatching { out.close() }
                }
            } else {
                val (status, text) = responder()
                val bytes = text.toByteArray(StandardCharsets.UTF_8)
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        server.stop(0)
    }

    @Test
    fun aNormalResponseStillComesBackWhole() = runBlocking {
        responder = { 200 to """{"ok":true}""" }
        val response = AiHttp.call(request(), CONNECT_MS, READ_MS)
        assertEquals(200, response.status)
        assertTrue(response.body.contains("\"ok\":true"))
    }

    @Test
    fun oversizedResponseBodyFailsAsMalformed() = runBlocking {
        // One byte past the client's cap: refused, not buffered whole into memory.
        // Keep MAX_BODY_BYTES in sync with AiHttp's response limit.
        responder = { 200 to "x".repeat(MAX_BODY_BYTES + 1) }
        try {
            AiHttp.call(request(), CONNECT_MS, READ_MS)
            fail("expected AiHttpException")
        } catch (e: AiHttpException) {
            assertEquals(AiFailure.Malformed, e.failure)
        }
    }

    @Test
    fun aDribblingResponseHitsTheTotalDeadline() = runBlocking {
        try {
            withTimeout(15_000) {
                AiHttp.call(request("/dribble"), 200, 400)
            }
            fail("expected AiHttpException")
        } catch (e: AiHttpException) {
            assertEquals(AiFailure.Timeout, e.failure)
        }
    }

    // region streaming ---------------------------------------------------------

    @Test
    fun streamDeliversEachDataPayloadOnce() = runBlocking {
        responder = {
            200 to "data: {\"a\":1}\n\ndata: {\"b\":2}\n\n: keep-alive\n\ndata: [DONE]\n\n"
        }
        val seen = mutableListOf<String>()
        AiHttp.stream(request(), CONNECT_MS, READ_MS, 10_000, { seen += it }) { _, _ ->
            AiFailure.Rejected
        }
        assertEquals(listOf("{\"a\":1}", "{\"b\":2}", "[DONE]"), seen)
    }

    @Test
    fun streamJoinsMultilineDataAndFlushesTheTail() = runBlocking {
        // Consecutive data: lines are one payload; a payload with no blank line
        // before the body ends is still delivered.
        responder = { 200 to "data: part1\ndata: part2\n\ndata: tail" }
        val seen = mutableListOf<String>()
        AiHttp.stream(request(), CONNECT_MS, READ_MS, 10_000, { seen += it }) { _, _ ->
            AiFailure.Rejected
        }
        assertEquals(listOf("part1\npart2", "tail"), seen)
    }

    @Test
    fun streamFailsNonSuccessStatusesThroughTheMapper() = runBlocking {
        responder = { 429 to """{"error":{"type":"rate_limit_error"}}""" }
        try {
            AiHttp.stream(request(), CONNECT_MS, READ_MS, 10_000, { _ -> }) { status, _ ->
                assertEquals(429, status)
                AiFailure.RateLimited
            }
            fail("expected AiHttpException")
        } catch (e: AiHttpException) {
            assertEquals(AiFailure.RateLimited, e.failure)
        }
    }

    @Test
    fun aDribblingStreamHitsItsDeadline() = runBlocking {
        try {
            withTimeout(15_000) {
                // The per-read timeout stays huge so only the total deadline can end it.
                AiHttp.stream(request("/dribble"), 5_000, 60_000, 400, { _ -> }) { _, _ ->
                    AiFailure.Rejected
                }
            }
            fail("expected AiHttpException")
        } catch (e: AiHttpException) {
            assertEquals(AiFailure.Timeout, e.failure)
        }
    }

    // endregion

    private companion object {
        const val CONNECT_MS = 5_000
        const val READ_MS = 5_000
        // AiHttp refuses bodies past 4 MiB; the test sends one byte more.
        const val MAX_BODY_BYTES = 4 * 1024 * 1024
        const val DRIBBLE_INTERVAL_MS = 50L
        const val DRIBBLE_MS = 3_000L
        val DRIBBLE_BYTE = byteArrayOf('x'.code.toByte())
    }
}
