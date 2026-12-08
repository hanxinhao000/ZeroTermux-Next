package dev.zerotermux.report.data

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * A minimal HTTP/1.1 server that captures one POST's method, path, headers and body — the
 * report endpoint contract is small enough that TestHttpServer's GET machinery does not fit.
 */
private class CaptureServer {

    class Request(
        val method: String,
        val path: String,
        val contentType: String?,
        val body: String,
    )

    val requests = CopyOnWriteArrayList<Request>()
    val acceptCount = AtomicInteger(0)

    @Volatile var status = 200

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val clients = CopyOnWriteArrayList<Socket>()

    val port: Int get() = serverSocket?.localPort ?: -1
    val endpoint get() = "http://127.0.0.1:$port"

    fun start(): CaptureServer {
        val socket = ServerSocket(0, 20, InetAddress.getLoopbackAddress())
        serverSocket = socket
        running.set(true)
        acceptThread = Thread({
            while (running.get()) {
                val client = try {
                    socket.accept()
                } catch (e: Exception) {
                    break
                }
                clients += client
                acceptCount.incrementAndGet()
                Thread({ handle(client) }, "report-test-conn").apply {
                    isDaemon = true
                    start()
                }
            }
        }, "report-test-accept").apply {
            isDaemon = true
            start()
        }
        return this
    }

    fun stop() {
        running.set(false)
        try {
            serverSocket?.close()
        } catch (e: Exception) {
        }
        clients.forEach {
            try {
                it.close()
            } catch (e: Exception) {
            }
        }
        acceptThread?.join(2_000)
    }

    private fun handle(client: Socket) {
        try {
            client.soTimeout = 10_000
            val input = client.getInputStream()
            val head = StringBuilder()
            val one = ByteArray(1)
            // Read headers byte by byte until the blank line; bodies stay small in tests.
            while (!head.endsWith("\r\n\r\n")) {
                val read = input.read(one)
                if (read < 0) return
                head.append(one[0].toInt().toChar())
            }
            val lines = head.toString().split("\r\n")
            val parts = lines.first().split(" ")
            var contentLength = 0
            var contentType: String? = null
            for (line in lines.drop(1)) {
                val colon = line.indexOf(':')
                if (colon <= 0) continue
                val name = line.substring(0, colon).trim()
                val value = line.substring(colon + 1).trim()
                if (name.equals("content-length", ignoreCase = true)) {
                    contentLength = value.toIntOrNull() ?: 0
                }
                if (name.equals("content-type", ignoreCase = true)) contentType = value
            }
            val bodyBytes = ByteArray(contentLength)
            var offset = 0
            while (offset < contentLength) {
                val read = input.read(bodyBytes, offset, contentLength - offset)
                if (read < 0) break
                offset += read
            }
            requests += Request(
                method = parts.getOrElse(0) { "" },
                path = parts.getOrElse(1) { "" },
                contentType = contentType,
                body = String(bodyBytes, 0, offset, StandardCharsets.UTF_8),
            )
            val out = client.getOutputStream()
            val phrase = if (status in 200..299) "OK" else "Error"
            out.write(
                "HTTP/1.1 $status $phrase\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    .toByteArray(StandardCharsets.ISO_8859_1)
            )
            out.flush()
        } catch (e: Exception) {
            // Client went away; assertions happen on the recorded outcome.
        } finally {
            try {
                client.close()
            } catch (e: Exception) {
            }
        }
    }
}

class ProblemReportSenderTest {

    private lateinit var server: CaptureServer

    @Before
    fun setUp() {
        server = CaptureServer().start()
    }

    @After
    fun tearDown() {
        server.stop()
    }

    private fun sender(allowInsecureHttp: Boolean = true) =
        ProblemReportSender(server.endpoint, allowInsecureHttp = allowInsecureHttp)

    @Test
    fun `send posts the json to the reports path`() = runBlocking {
        val json = """{"format":"zerotermux-problem-report","schema":1,"kind":"crash"}"""
        val result = sender().send(json)
        assertEquals(SendResult.Sent, result)
        val request = server.requests.single()
        assertEquals("POST", request.method)
        assertEquals("/v1/reports", request.path)
        assertEquals("application/json; charset=utf-8", request.contentType)
        assertEquals(json, request.body)
    }

    @Test
    fun `a non-2xx answer is a failure`() = runBlocking {
        server.status = 500
        assertEquals(SendResult.Failed, sender().send("{}"))
        server.status = 429
        assertEquals(SendResult.Failed, sender().send("{}"))
    }

    @Test
    fun `a refused connection is a failure and a later send can succeed`() = runBlocking {
        server.stop()
        val dead = ProblemReportSender("http://127.0.0.1:1", allowInsecureHttp = true)
        assertEquals(SendResult.Failed, dead.send("{}"))
        // Retry on a live endpoint: the same report goes through unchanged.
        server = CaptureServer().start()
        val json = """{"schema":1}"""
        assertEquals(SendResult.Sent, sender().send(json))
        assertEquals(json, server.requests.single().body)
    }

    @Test
    fun `https is required unless insecure http is allowed`() = runBlocking {
        // A plaintext endpoint is refused before any connection is attempted.
        val plain = ProblemReportSender("http://127.0.0.1:${server.port}", allowInsecureHttp = false)
        assertEquals(SendResult.Failed, plain.send("{}"))
        assertTrue(server.requests.isEmpty())
        // The same endpoint with the debug-only allowance reaches the server.
        assertEquals(SendResult.Sent, sender().send("{}"))
        assertEquals(1, server.requests.size)
    }

    @Test
    fun `a blank endpoint fails without touching the network`() = runBlocking {
        assertEquals(
            SendResult.Failed,
            ProblemReportSender("   ", allowInsecureHttp = true).send("{}"),
        )
    }
}
