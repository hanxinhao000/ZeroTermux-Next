package dev.zerotermux.server.data

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * `SocketListener` over real loopback sockets: the accept loop, per-connection HTTP
 * phase and runtime accounting run for real, so abuse cases (oversized chunk
 * declarations, handler crashes, connection floods) are exercised end to end.
 */
class SocketListenerTest {

    private val scopes = mutableListOf<CoroutineScope>()
    private val listeners = mutableListOf<SocketListener>()

    @After
    fun tearDown() {
        listeners.forEach { it.close() }
        scopes.forEach { it.cancel() }
    }

    private fun newListener(
        route: suspend (HttpRequestHead, HttpBodyReader) -> HttpReply =
            { _, _ -> HttpReply.Fixed(200, body = OK_BODY) },
        onConnectionError: (Throwable) -> Unit = {},
        requestTimeoutMs: Long = 30_000,
        sseKeepaliveMs: Long = 15_000,
        wsPingIntervalMs: Long = 15_000,
        wsPongTimeoutMs: Long = 15_000,
        routeDisconnectPollMs: Long = 200,
        uploadIdleTimeoutMs: Long = HTTP_READ_TIMEOUT_MS,
        maxContentLength: (String) -> Long = { HttpLimits.MAX_BODY_BYTES },
    ): Int {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also(scopes::add)
        val listener = SocketListener(
            scope,
            route,
            onConnectionError = onConnectionError,
            requestTimeoutMs = requestTimeoutMs,
            sseKeepaliveMs = sseKeepaliveMs,
            wsPingIntervalMs = wsPingIntervalMs,
            wsPongTimeoutMs = wsPongTimeoutMs,
            routeDisconnectPollMs = routeDisconnectPollMs,
            uploadIdleTimeoutMs = uploadIdleTimeoutMs,
            maxContentLength = maxContentLength,
        ).also(listeners::add)
        val port = ServerSocket(0).use { it.localPort }
        val bound = listener.bind(listOf(InetAddress.getByName("127.0.0.1")), port, null)
        assertEquals(1, bound)
        return port
    }

    /** Sends [request] raw and reads until the server closes or the read times out. */
    private fun exchange(port: Int, request: String): String {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 2_000)
            socket.soTimeout = 5_000
            socket.getOutputStream().write(request.toByteArray(Charsets.ISO_8859_1))
            socket.getOutputStream().flush()
            val reply = StringBuilder()
            val buffer = ByteArray(8 * 1024)
            try {
                while (true) {
                    val read = socket.getInputStream().read(buffer)
                    if (read < 0) break
                    reply.append(String(buffer, 0, read, Charsets.ISO_8859_1))
                }
            } catch (e: SocketTimeoutException) {
                fail("server kept the connection open without finishing the reply")
            } catch (e: java.net.SocketException) {
                // A reset is the peer's close arriving while request bytes were
                // still unread; whatever was read is still the reply.
            }
            return reply.toString()
        }
    }

    @Test
    fun oversizedChunkLengthGets413AndListenerSurvives() {
        val port = newListener()
        // A normal chunk, then a declared size that overflows a naive
        // out.size() + size comparison — the regression this guards crashed the process.
        val exploit = "POST /mcp/x HTTP/1.1\r\n" +
            "Host: test\r\n" +
            "Transfer-Encoding: chunked\r\n" +
            "\r\n" +
            "1\r\nA\r\n" +
            "7fffffffffffffff\r\n"
        val reply = exchange(port, exploit)
        assertTrue("expected 413, got: ${reply.take(80)}", reply.startsWith("HTTP/1.1 413"))

        val ok = exchange(port, "GET / HTTP/1.1\r\nHost: test\r\nConnection: close\r\n\r\n")
        assertTrue("listener did not survive: ${ok.take(80)}", ok.startsWith("HTTP/1.1 200"))
    }

    @Test
    fun escapedHandlerErrorClosesOnlyThatConnection() {
        val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val port = newListener(
            route = { head, _ ->
                if (head.path == "/upgrade") {
                    // An upgrade session's failure escapes serve() — serve only maps
                    // WsException to a close code, everything else is a bug.
                    HttpReply.Upgrade(
                        listOf(
                            "Upgrade" to "websocket",
                            "Connection" to "Upgrade",
                            "Sec-WebSocket-Accept" to "dGVzdA==",
                        ),
                    ) {
                        throw IllegalStateException("handler boom")
                    }
                } else {
                    HttpReply.Fixed(200, body = OK_BODY)
                }
            },
            onConnectionError = { errors += it },
        )

        val reply = exchange(port, "GET /upgrade HTTP/1.1\r\nHost: test\r\n\r\n")
        assertTrue("expected the 101 handshake, got: ${reply.take(80)}", reply.startsWith("HTTP/1.1 101"))
        assertEquals(1, errors.size)
        assertTrue(errors.single() is IllegalStateException)

        val ok = exchange(port, "GET / HTTP/1.1\r\nHost: test\r\nConnection: close\r\n\r\n")
        assertTrue("listener did not survive: ${ok.take(80)}", ok.startsWith("HTTP/1.1 200"))
    }

    /** A route that only serves bodies to a bearer credential, like the real ones. */
    private val bearerRoute: suspend (HttpRequestHead, HttpBodyReader) -> HttpReply =
        { head, body ->
            if (head.header("Authorization") == "Bearer good") {
                HttpReply.Fixed(200, body = body.read(HttpLimits.MAX_BODY_BYTES))
            } else {
                HttpReply.Fixed(401)
            }
        }

    @Test
    fun unauthenticatedBodyIsCappedAtTheAnonymousBudget() {
        val port = newListener(route = bearerRoute)
        // Declares the full 8 MiB but sends none of it: the post-route drain hits the
        // 64 KiB budget and answers 413 without buffering the advertised size.
        val reply = exchange(
            port,
            "POST /x HTTP/1.1\r\nHost: t\r\nContent-Length: 8388608\r\n\r\n",
        )
        assertTrue("expected 413, got: ${reply.take(80)}", reply.startsWith("HTTP/1.1 413"))
    }

    @Test
    fun unauthenticatedSmallBodyStillAnswers() {
        val port = newListener(route = bearerRoute)
        val reply = exchange(
            port,
            "POST /x HTTP/1.1\r\nHost: t\r\nContent-Length: 4\r\nConnection: close\r\n\r\npair",
        )
        assertTrue("expected 401, got: ${reply.take(80)}", reply.startsWith("HTTP/1.1 401"))
    }

    @Test
    fun authenticatedLargeBodyStillReads() {
        val port = newListener(route = bearerRoute)
        val size = 1024 * 1024
        val reply = exchange(
            port,
            "POST /x HTTP/1.1\r\nHost: t\r\nAuthorization: Bearer good\r\n" +
                "Content-Length: $size\r\nConnection: close\r\n\r\n" +
                "x".repeat(size),
        )
        assertTrue("expected 200, got: ${reply.take(80)}", reply.startsWith("HTTP/1.1 200"))
        assertTrue(reply.contains("Content-Length: $size"))
    }

    @Test
    fun streamReplyIsChunkedFramed() {
        val port = newListener(route = { _, _ ->
            HttpReply.Stream(
                200,
                chunks = kotlinx.coroutines.flow.flowOf(
                    "a".toByteArray(Charsets.UTF_8),
                    "b".toByteArray(Charsets.UTF_8),
                ),
            )
        })
        val reply = exchange(
            port,
            "GET /events HTTP/1.1\r\nHost: t\r\nConnection: close\r\n\r\n",
        )
        assertTrue("expected chunked framing, got: ${reply.take(120)}", reply.contains("Transfer-Encoding: chunked"))
        assertTrue(reply.contains("1\r\na\r\n1\r\nb\r\n0\r\n\r\n"))
    }

    @Test
    fun requestDeadlineKillsStalledBody() {
        val port = newListener(requestTimeoutMs = 400)
        // Announces a body it never sends; the shared head+body deadline closes the
        // connection instead of letting it idle on the per-read timeout.
        val reply = exchange(
            port,
            "POST /x HTTP/1.1\r\nHost: t\r\nContent-Length: 64\r\n\r\n",
        )
        assertTrue("expected the server to close without a reply, got: ${reply.take(80)}", reply.isEmpty())

        val ok = exchange(port, "GET / HTTP/1.1\r\nHost: test\r\nConnection: close\r\n\r\n")
        assertTrue("listener did not survive: ${ok.take(80)}", ok.startsWith("HTTP/1.1 200"))
    }

    @Test
    fun requestDeadlineKillsTrickledHead() {
        val port = newListener(requestTimeoutMs = 500)
        Socket().use { socket ->
            socket.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 2_000)
            socket.soTimeout = 5_000
            val out = socket.getOutputStream()
            out.write("POST /x HTTP/1.1\r\n".toByteArray(Charsets.ISO_8859_1))
            out.flush()
            try {
                // One byte every 120 ms: every read succeeds, yet the shared deadline
                // still kills the request partway through the headers.
                "Host: t\r\n\r\n".forEach { c ->
                    out.write(byteArrayOf(c.code.toByte()))
                    out.flush()
                    Thread.sleep(120)
                }
            } catch (e: java.net.SocketException) {
                // The deadline closed the connection mid-drip — the expected outcome.
            }
            val reply = StringBuilder()
            val buffer = ByteArray(1024)
            try {
                while (true) {
                    val read = socket.getInputStream().read(buffer)
                    if (read < 0) break
                    reply.append(String(buffer, 0, read, Charsets.ISO_8859_1))
                }
            } catch (e: SocketTimeoutException) {
                fail("server kept a trickled request open past its deadline")
            } catch (e: java.net.SocketException) {
                // Closed with unread request bytes in flight — a reset, not a FIN.
            }
            assertTrue("expected no reply, got: ${reply.take(80)}", reply.isEmpty())
        }

        val ok = exchange(port, "GET / HTTP/1.1\r\nHost: test\r\nConnection: close\r\n\r\n")
        assertTrue("listener did not survive: ${ok.take(80)}", ok.startsWith("HTTP/1.1 200"))
    }

    @Test
    fun perSourceAddressCapClosesConnectionsPastTheLimit() {
        val port = newListener()
        val held = (1..8).map {
            Socket().apply {
                connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 2_000)
            }
        }
        try {
            // The ninth connection from the same source address is accepted then closed.
            Socket().use { extra ->
                extra.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 2_000)
                extra.soTimeout = 5_000
                val closed = try {
                    extra.getInputStream().read() < 0
                } catch (e: java.net.SocketException) {
                    true
                }
                assertTrue("expected the over-cap connection to be closed", closed)
            }
        } finally {
            held.forEach { runCatching { it.close() } }
        }
    }

    @Test
    fun overCapConnectionsAreNotCounted() {
        val port = newListener()
        val listener = listeners.single()
        val held = (1..8).map {
            Socket().apply {
                connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 2_000)
            }
        }
        try {
            // Wait until all eight held connections are accounted for.
            val settleBy = System.currentTimeMillis() + 2_000
            while (listener.runtime.value.connectedClients != 8 &&
                System.currentTimeMillis() < settleBy
            ) {
                Thread.sleep(10)
            }
            assertEquals(8, listener.runtime.value.connectedClients)

            // Two connections past the per-source cap: accepted, closed, and — the
            // regression — never counted, because the old code fell through the
            // synchronized block into the accounting below it.
            repeat(2) {
                Socket().use { extra ->
                    extra.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 2_000)
                    extra.soTimeout = 5_000
                    try {
                        while (extra.getInputStream().read() >= 0) {
                        }
                    } catch (e: java.net.SocketException) {
                    }
                }
            }
            Thread.sleep(400)
            assertEquals(8, listener.runtime.value.connectedClients)
        } finally {
            held.forEach { runCatching { it.close() } }
        }
    }

    @Test
    fun sseStreamEmitsKeepaliveCommentsAndReleasesSlotsAcrossReconnects() {
        val port = newListener(
            // Only the events path streams: the closing plain request must get a reply that ends.
            route = { head, _ ->
                if (head.path != "/api/events") return@newListener HttpReply.Fixed(200, body = OK_BODY)
                HttpReply.Stream(
                    200,
                    SSE_HEADERS,
                    kotlinx.coroutines.flow.flow {
                        kotlinx.coroutines.awaitCancellation()
                    },
                )
            },
            sseKeepaliveMs = 30,
        )
        val listener = listeners.single()

        var sawKeepalive = false
        repeat(12) {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 2_000)
                socket.soTimeout = 2_000
                socket.getOutputStream().write(
                    "GET /api/events HTTP/1.1\r\nHost: t\r\n\r\n".toByteArray(Charsets.ISO_8859_1),
                )
                socket.getOutputStream().flush()
                val buf = ByteArray(1024)
                val reply = StringBuilder()
                while (!reply.contains(": keepalive\n\n")) {
                    val read = socket.getInputStream().read(buf)
                    if (read < 0) break
                    reply.append(String(buf, 0, read, Charsets.UTF_8))
                }
                if (reply.contains(": keepalive\n\n")) sawKeepalive = true
            }
        }
        assertTrue("expected SSE keepalive comment line", sawKeepalive)
        awaitZeroClients(listener)

        val ok = exchange(port, "GET / HTTP/1.1\r\nHost: test\r\nConnection: close\r\n\r\n")
        assertTrue("listener rejected post-reconnect request: ${ok.take(80)}", ok.startsWith("HTTP/1.1 200"))
    }

    @Test
    fun webSocketSendsPingAndClosesSilentClientReleasingSlots() {
        val port = newListener(
            route = { head, _ ->
                val upgrade = WebSocket.upgradeHeaders(head) ?: return@newListener HttpReply.Fixed(200, body = OK_BODY)
                HttpReply.Upgrade(upgrade) { ws ->
                    while (ws.next() != null) {
                    }
                }
            },
            wsPingIntervalMs = 30,
            wsPongTimeoutMs = 50,
        )
        val listener = listeners.single()

        repeat(12) {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 2_000)
                socket.soTimeout = 2_000
                val out = socket.getOutputStream()
                out.write(
                    (
                        "GET /api/terminal/1 HTTP/1.1\r\n" +
                            "Host: t\r\n" +
                            "Upgrade: websocket\r\n" +
                            "Connection: Upgrade\r\n" +
                            "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n" +
                            "Sec-WebSocket-Version: 13\r\n\r\n"
                        ).toByteArray(Charsets.ISO_8859_1),
                )
                out.flush()
                val input = socket.getInputStream()
                // Read until the HTTP 101 header terminator.
                val headBuf = StringBuilder()
                while (!headBuf.endsWith("\r\n\r\n")) {
                    val b = input.read()
                    if (b < 0) fail("unexpected EOF during upgrade")
                    headBuf.append(b.toChar())
                }
                assertTrue(headBuf.toString().startsWith("HTTP/1.1 101"))
                // Expect a server ping frame (0x89, 0x00) and ignore it so the server closes us.
                val b0 = input.read()
                val b1 = input.read()
                assertEquals(0x89, b0)
                assertEquals(0x00, b1)
                val eof = try {
                    input.read() < 0
                } catch (_: java.net.SocketException) {
                    true
                }
                assertTrue("expected silent WebSocket client to be closed", eof)
            }
        }
        awaitZeroClients(listener)

        val ok = exchange(port, "GET / HTTP/1.1\r\nHost: test\r\nConnection: close\r\n\r\n")
        assertTrue("listener rejected post-reconnect request: ${ok.take(80)}", ok.startsWith("HTTP/1.1 200"))
    }

    /**
     * The rebind a listener makes when one of two addresses leaves: the connection on the
     * address that stays keeps answering, the one on the address that left is closed. This
     * is the shared rebind path of the MCP and remote listeners; the TLS accept branch
     * needs Android's peek and is covered on device instead.
     */
    @Test
    fun rebindKeepsConnectionsOnAddressesThatStayAndClosesTheRest() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also(scopes::add)
        val listener = SocketListener(scope, { _, _ -> HttpReply.Fixed(200, body = OK_BODY) })
            .also(listeners::add)
        val port = ServerSocket(0).use { it.localPort }
        val both = listOf("127.0.0.1", "127.0.0.2").map { InetAddress.getByName(it) }
        assertEquals(2, listener.bind(both, port, null))

        Socket().use { kept ->
            kept.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 2_000)
            kept.soTimeout = 5_000
            Socket().use { dropped ->
                dropped.connect(InetSocketAddress(InetAddress.getByName("127.0.0.2"), port), 2_000)
                dropped.soTimeout = 5_000

                // The kernel completes a connect before accept() runs; wait for both to be
                // accepted so the rebind sees them as live clients, not queued ones.
                val deadline = System.currentTimeMillis() + 5_000
                while (listener.runtime.value.connectedClients < 2) {
                    if (System.currentTimeMillis() > deadline) fail("both connections were not accepted")
                    Thread.sleep(10)
                }

                assertEquals(1, listener.bind(listOf(InetAddress.getByName("127.0.0.1")), port, null))

                kept.getOutputStream().write("GET / HTTP/1.1\r\nHost: test\r\n\r\n".toByteArray())
                kept.getOutputStream().flush()
                val head = StringBuilder()
                while (!head.endsWith("\r\n\r\n")) {
                    val byte = kept.getInputStream().read()
                    assertTrue(byte >= 0)
                    head.append(byte.toChar())
                }
                assertTrue(head.startsWith("HTTP/1.1 200"))

                assertEquals(-1, dropped.getInputStream().read())
            }
        }
    }

    private fun awaitZeroClients(listener: SocketListener) {
        val settleBy = System.currentTimeMillis() + 3_000
        while (listener.runtime.value.connectedClients != 0 && System.currentTimeMillis() < settleBy) {
            Thread.sleep(20)
        }
        assertEquals(0, listener.runtime.value.connectedClients)
    }

    @Test
    fun suspendedRouteIsCancelledWhenPeerDisconnects() {
        val entered = java.util.concurrent.CountDownLatch(1)
        val cancelled = java.util.concurrent.CountDownLatch(1)
        val port = newListener(
            route = { _, body ->
                body.read(HttpLimits.MAX_BODY_BYTES)
                entered.countDown()
                try {
                    kotlinx.coroutines.awaitCancellation()
                } finally {
                    cancelled.countDown()
                }
            },
            routeDisconnectPollMs = 30,
        )
        val listener = listeners.single()

        Socket().use { socket ->
            socket.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 2_000)
            val payload = "{\"cmd\":\"sleep 10\"}"
            socket.getOutputStream().write(
                (
                    "POST /api/tools/call HTTP/1.1\r\n" +
                        "Host: t\r\n" +
                        "Content-Length: ${payload.length}\r\n\r\n" +
                        payload
                    ).toByteArray(Charsets.ISO_8859_1),
            )
            socket.getOutputStream().flush()
            assertTrue("route did not start", entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
        }

        assertTrue("suspended route was not cancelled on disconnect", cancelled.await(2, java.util.concurrent.TimeUnit.SECONDS))
        awaitZeroClients(listener)
    }

    @Test
    fun largeStreamingUploadSucceedsPastDefaultBodyCap() {
        val stagingDir = java.nio.file.Files.createTempDirectory("upload-test").toFile()
        try {
            val totalBytes = HttpLimits.MAX_BODY_BYTES + 1024 * 1024
            var receivedSize = -1L
            val port = newListener(
                route = { head, body ->
                    if (head.path == "/mcp/svc/backups/upload") {
                        val target = java.io.File(stagingDir, "upload.bin")
                        target.outputStream().use { out -> body.copyTo(out, head.contentLength) }
                        receivedSize = target.length()
                        HttpReply.Fixed(201, body = OK_BODY)
                    } else {
                        HttpReply.Fixed(404)
                    }
                },
                maxContentLength = { path ->
                    if (path == "/mcp/svc/backups/upload") McpBackupUploadRoute.MAX_BYTES else HttpLimits.MAX_BODY_BYTES
                },
            )
            Socket().use { socket ->
                socket.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 2_000)
                socket.soTimeout = 10_000
                val out = socket.getOutputStream()
                out.write(
                    (
                        "POST /mcp/svc/backups/upload HTTP/1.1\r\n" +
                            "Host: t\r\n" +
                            "Content-Type: application/octet-stream\r\n" +
                            "Content-Length: $totalBytes\r\n" +
                            "Connection: close\r\n\r\n"
                        ).toByteArray(Charsets.ISO_8859_1),
                )
                val block = ByteArray(64 * 1024) { 0x5A }
                var remaining = totalBytes
                while (remaining > 0) {
                    val step = minOf(remaining, block.size.toLong()).toInt()
                    out.write(block, 0, step)
                    remaining -= step
                }
                out.flush()
                val reply = socket.getInputStream().readBytes().toString(Charsets.ISO_8859_1)
                assertTrue("expected 201, got: ${reply.take(80)}", reply.startsWith("HTTP/1.1 201"))
            }
            assertEquals(totalBytes, receivedSize)
        } finally {
            stagingDir.deleteRecursively()
        }
    }

    @Test
    fun rejectedUploadRepliesWithoutAnonymousDrainMaskingStatus() {
        val port = newListener(
            route = { _, _ -> HttpReply.Fixed(401, listOf("WWW-Authenticate" to "Bearer")) },
            maxContentLength = { path ->
                if (path == "/mcp/svc/backups/upload") McpBackupUploadRoute.MAX_BYTES else HttpLimits.MAX_BODY_BYTES
            },
        )
        val reply = exchange(
            port,
            "POST /mcp/svc/backups/upload HTTP/1.1\r\n" +
                "Host: t\r\n" +
                "Content-Length: 20971520\r\n\r\n",
        )
        assertTrue("expected 401 without 413 masking, got: ${reply.take(80)}", reply.startsWith("HTTP/1.1 401"))
    }

    @Test
    fun stalledUploadTimesOutUnderUploadIdleDeadline() {
        val timedOut = java.util.concurrent.CountDownLatch(1)
        val port = newListener(
            route = { head, body ->
                try {
                    body.copyTo(java.io.ByteArrayOutputStream(), head.contentLength)
                    HttpReply.Fixed(201)
                } catch (e: SocketTimeoutException) {
                    timedOut.countDown()
                    throw e
                }
            },
            requestTimeoutMs = 5_000,
            uploadIdleTimeoutMs = 150,
            maxContentLength = { McpBackupUploadRoute.MAX_BYTES },
        )
        val listener = listeners.single()
        Socket().use { socket ->
            socket.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 2_000)
            socket.getOutputStream().write(
                (
                    "POST /mcp/svc/backups/upload HTTP/1.1\r\n" +
                        "Host: t\r\n" +
                        "Content-Length: 1048576\r\n\r\n" +
                        "partial"
                    ).toByteArray(Charsets.ISO_8859_1),
            )
            socket.getOutputStream().flush()
            assertTrue("stalled upload did not hit idle timeout", timedOut.await(3, java.util.concurrent.TimeUnit.SECONDS))
        }
        awaitZeroClients(listener)
    }

    @Test
    fun downloadStreamNotifiesCompletionOnlyAfterTerminalChunk() {
        val stagingDir = java.nio.file.Files.createTempDirectory("download-test").toFile()
        try {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also(scopes::add)
            val staging = McpBackupStaging(stagingDir, scope)
            val file = runBlocking { staging.createFile() }.apply { writeText("backup-payload") }
            val entry = staging.publish(file, "export.tar.zst")
            val downloadRoute = McpBackupDownloadRoute(staging)
            val port = newListener(route = { head, _ -> downloadRoute.route(head) })

            Socket().use { socket ->
                socket.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 2_000)
                socket.soTimeout = 5_000
                socket.getOutputStream().write(
                    (
                        "GET ${McpBackupDownloadRoute.PATH} HTTP/1.1\r\n" +
                            "Host: t\r\n" +
                            "Authorization: Bearer ${entry.token}${McpBackupDownloadRoute.TICKET_SUFFIX}\r\n" +
                            "Connection: close\r\n\r\n"
                        ).toByteArray(Charsets.ISO_8859_1),
                )
                socket.getOutputStream().flush()
                val response = socket.getInputStream().readBytes().toString(Charsets.ISO_8859_1)
                assertTrue("Expected 200 OK, got:\n$response", response.startsWith("HTTP/1.1 200"))
                assertTrue("Expected terminal chunk, got:\n$response", response.contains("0\r\n\r\n"))
                assertTrue("Expected payload, got:\n$response", response.contains("backup-payload"))
            }
            val deadline = System.currentTimeMillis() + 2_000
            while (file.exists() && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }
            assertTrue("completed download file must be deleted after terminal chunk", !file.exists())
        } finally {
            stagingDir.deleteRecursively()
        }
    }

    private companion object {
        val OK_BODY = "ok".toByteArray(Charsets.UTF_8)
    }
}
