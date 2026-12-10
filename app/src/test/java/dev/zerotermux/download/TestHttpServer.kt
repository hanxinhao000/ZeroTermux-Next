package dev.zerotermux.download

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPOutputStream

/**
 * A minimal HTTP/1.1 server for downloader tests, built on [ServerSocket] so the unit-test
 * classpath needs no jdk.httpserver module. GET requests are answered from [content]: a
 * Range header gets a 206 slice, anything else a 200 with the whole body. The public
 * knobs shape throttling, delays, disconnects and malformed responses; each connection
 * is served on its own daemon thread and closed after one request.
 */
internal class TestHttpServer(
    val content: ByteArray,
) : Closeable {

    /** One logged request; [remotePort] distinguishes reconnects after a network change. */
    class RequestInfo(
        val index: Int,
        val method: String,
        val path: String,
        val hasRange: Boolean,
        val rangeStart: Long,
        val rangeEnd: Long,
        val remotePort: Int,
        val acceptEncoding: String?,
    )

    // Response shaping; every knob is read on the connection thread per request.
    @Volatile var ignoreRange = false
    @Volatile var forcedStatus = 0
    @Volatile var htmlBody = false
    @Volatile var wrongContentRange = false
    @Volatile var wrongContentLength = false
    @Volatile var responseDelayMs = 0L
    @Volatile var bytesPerSecond = 0L
    // The site dies once it has sent this many bytes in total: new requests get 500 and bodies
    // already in flight stop mid-transfer, so a test sees a real mid-download failure however
    // fast or slow the machine schedules the connections.
    @Volatile var failAfterBytesSent = Long.MAX_VALUE
    val failFirstRequests = AtomicInteger(0)

    // Per-request-index knobs: -1 means every request, otherwise only that request index
    // (the value of RequestInfo.index) gets the behavior. They let a test break exactly
    // one connection while the rest of the download proceeds normally.
    @Volatile var stallRequestIndex = -1
    @Volatile var stallAfterBytes = -1L
    @Volatile var stallMs = 0L
    @Volatile var disconnectRequestIndex = -1
    @Volatile var disconnectAfterBytes = -1L
    @Volatile var resetRequestIndex = -1
    @Volatile var resetAfterBytes = -1L

    /**
     * Absolute file offsets served with every byte flipped for the next
     * [corruptRequestsRemaining] requests that overlap them; used to make one chunk fail
     * its hash once and prove only that block is fetched again.
     */
    @Volatile var corruptOnceRanges = emptyList<LongRange>()
    val corruptRequestsRemaining = AtomicInteger(0)

    /** Runs on the connection thread after the request is logged, before responding. */
    @Volatile var requestHook: ((RequestInfo) -> Unit)? = null

    /**
     * When set and it returns a pair, the response is that status with a Location
     * header instead of content; null lets the request serve normally. Redirect
     * targets are paths on this server — the downloader resolves them per hop.
     */
    @Volatile var redirectResponder: ((RequestInfo) -> Pair<Int, String>?)? = null

    /**
     * When set and it returns a status, the response is that status with no body
     * instead of content; null lets the request serve normally. Unlike [forcedStatus]
     * it can answer differently per request, e.g. a transient status once and a
     * normal response afterwards.
     */
    @Volatile var statusResponder: ((RequestInfo) -> Int?)? = null

    /**
     * When set, plain 200 responses are gzip-encoded unless the request explicitly
     * accepts only the identity encoding — the shape a compressing mirror takes
     * when the client lets it choose.
     */
    @Volatile var gzipWithoutIdentity = false

    val requests = CopyOnWriteArrayList<RequestInfo>()
    val requestCount = AtomicInteger(0)
    val bytesSent = AtomicLong(0)
    val accepted = AtomicInteger(0)
    val peakConcurrent = AtomicInteger(0)
    val rangedRequests = AtomicInteger(0)
    val plainRequests = AtomicInteger(0)

    private val concurrent = AtomicInteger(0)
    private val clientSockets = ConcurrentHashMap.newKeySet<Socket>()
    private val running = AtomicBoolean(false)
    private val nextRequestIndex = AtomicInteger(0)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    val port: Int get() = serverSocket?.localPort ?: -1
    val site: DownloadSite get() = DownloadSite("http://127.0.0.1:$port/")

    fun start(): TestHttpServer {
        val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        serverSocket = socket
        running.set(true)
        acceptThread = Thread({
            while (running.get()) {
                val client = try {
                    socket.accept()
                } catch (e: IOException) {
                    break
                }
                clientSockets += client
                accepted.incrementAndGet()
                Thread({ handle(client) }, "test-http-conn")
                    .apply { isDaemon = true }
                    .start()
            }
        }, "test-http-accept").apply {
            isDaemon = true
            start()
        }
        return this
    }

    fun stop() {
        running.set(false)
        try {
            serverSocket?.close()
        } catch (e: IOException) {
        }
        clientSockets.forEach {
            try {
                it.close()
            } catch (e: IOException) {
            }
        }
        acceptThread?.join(2_000)
    }

    override fun close() = stop()

    private fun handle(client: Socket) {
        val now = concurrent.incrementAndGet()
        peakConcurrent.accumulateAndGet(now) { a, b -> maxOf(a, b) }
        var resetRequested = false
        try {
            client.soTimeout = 15_000
            if (failFirstRequests.getAndUpdate { if (it > 0) it - 1 else it } > 0) {
                // RST right after accept: the client sees a reset instead of a response.
                client.setSoLinger(true, 0)
                return
            }
            val request = readRequest(client) ?: return
            val index = nextRequestIndex.incrementAndGet()
            requestCount.incrementAndGet()
            val info = RequestInfo(
                index = index,
                method = request.method,
                path = request.path,
                hasRange = request.hasRange,
                rangeStart = request.rangeStart,
                rangeEnd = request.rangeEnd,
                remotePort = client.port,
                acceptEncoding = request.acceptEncoding,
            )
            requests += info
            requestHook?.invoke(info)
            resetRequested = respond(client, info, request)
        } catch (e: IOException) {
            // The client went away or was reset mid-response; tests assert on outcomes.
        } finally {
            concurrent.decrementAndGet()
            clientSockets -= client
            if (resetRequested) {
                try {
                    client.setSoLinger(true, 0)
                } catch (e: IOException) {
                }
            }
            try {
                client.close()
            } catch (e: IOException) {
            }
        }
    }

    private data class HttpRequest(
        val method: String,
        val path: String,
        val hasRange: Boolean,
        val rangeStart: Long,
        val rangeEnd: Long,
        val acceptEncoding: String?,
    )

    /** Per-request effective knobs, resolved from the index-scoped server settings. */
    private class BodyProfile(
        val stallAfterBytes: Long,
        val stallMs: Long,
        val disconnectAfterBytes: Long,
        val resetAfterBytes: Long,
        val corrupt: Boolean,
    )

    private fun profileFor(index: Int): BodyProfile {
        fun scoped(requestIndex: Int, value: Long) =
            if (requestIndex < 0 || requestIndex == index) value else -1L
        val corrupt = corruptOnceRanges.isNotEmpty() &&
            corruptRequestsRemaining.get() > 0
        if (corrupt) corruptRequestsRemaining.decrementAndGet()
        return BodyProfile(
            stallAfterBytes = scoped(stallRequestIndex, stallAfterBytes),
            stallMs = stallMs,
            disconnectAfterBytes = scoped(disconnectRequestIndex, disconnectAfterBytes),
            resetAfterBytes = scoped(resetRequestIndex, resetAfterBytes),
            corrupt = corrupt,
        )
    }

    private fun readRequest(client: Socket): HttpRequest? {
        val head = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        val input = client.getInputStream()
        val marker = "\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1)
        while (head.size() < MAX_HEAD_BYTES) {
            val read = input.read(buffer)
            if (read < 0) return null
            head.write(buffer, 0, read)
            val bytes = head.toByteArray()
            if (bytes.size >= marker.size &&
                bytes.copyOfRange(bytes.size - marker.size, bytes.size)
                    .contentEquals(marker)
            ) {
                break
            }
        }
        val text = String(head.toByteArray(), StandardCharsets.ISO_8859_1)
        val lines = text.split("\r\n")
        val parts = lines.firstOrNull()?.split(" ") ?: return null
        if (parts.size < 2) return null
        var hasRange = false
        var rangeStart = -1L
        var rangeEnd = -1L
        var acceptEncoding: String? = null
        for (line in lines.drop(1)) {
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val name = line.substring(0, colon).trim()
            val value = line.substring(colon + 1).trim()
            when {
                name.equals("range", ignoreCase = true) -> {
                    val match = RANGE_HEADER.find(value) ?: continue
                    hasRange = true
                    rangeStart = match.groupValues[1].toLongOrNull() ?: -1L
                    val endText = match.groupValues[2]
                    rangeEnd = if (endText.isEmpty()) -1L else endText.toLongOrNull() ?: -1L
                }
                name.equals("accept-encoding", ignoreCase = true) -> acceptEncoding = value
            }
        }
        return HttpRequest(parts[0], parts[1], hasRange, rangeStart, rangeEnd, acceptEncoding)
    }

    /** Writes the response; returns true when the connection must end in RST. */
    private fun respond(client: Socket, info: RequestInfo, request: HttpRequest): Boolean {
        val out = client.getOutputStream()
        if (responseDelayMs > 0) sleepMs(responseDelayMs)
        if (forcedStatus > 0) {
            writeHead(out, forcedStatus)
            return false
        }
        statusResponder?.invoke(info)?.let { status ->
            writeHead(out, status)
            return false
        }
        redirectResponder?.invoke(info)?.let { (status, location) ->
            writeHead(out, status, listOf("Location" to location))
            return false
        }
        if (bytesSent.get() > failAfterBytesSent) {
            writeHead(out, 500)
            return false
        }
        val profile = profileFor(info.index)
        return when {
            htmlBody -> {
                val body = HTML_BODY.toByteArray(StandardCharsets.UTF_8)
                writeHead(
                    out,
                    200,
                    listOf("Content-Type" to "text/html; charset=utf-8"),
                    body.size.toLong(),
                )
                writeBody(out, body, 0, body.size, profile)
            }
            request.hasRange && !ignoreRange -> serveRange(out, request, profile)
            else -> {
                if (request.hasRange) {
                    rangedRequests.incrementAndGet()
                } else {
                    plainRequests.incrementAndGet()
                }
                if (gzipWithoutIdentity &&
                    request.acceptEncoding?.contains("identity", ignoreCase = true) != true
                ) {
                    writeHead(
                        out,
                        200,
                        listOf(
                            "Content-Type" to "application/octet-stream",
                            "Content-Encoding" to "gzip",
                        ),
                    )
                    val zipped = ByteArrayOutputStream()
                    GZIPOutputStream(zipped).use { it.write(content) }
                    out.write(zipped.toByteArray())
                    out.flush()
                    bytesSent.addAndGet(content.size.toLong())
                    return false
                }
                val declared = if (wrongContentLength) {
                    (content.size.toLong() - CONTENT_LENGTH_LIE).coerceAtLeast(1)
                } else {
                    content.size.toLong()
                }
                writeHead(
                    out,
                    200,
                    listOf("Content-Type" to "application/octet-stream"),
                    declared,
                )
                writeBody(out, content, 0, content.size, profile)
            }
        }
    }

    private fun serveRange(out: OutputStream, request: HttpRequest, profile: BodyProfile): Boolean {
        rangedRequests.incrementAndGet()
        val size = content.size.toLong()
        val start = request.rangeStart
        if (start < 0 || start >= size) {
            writeHead(out, 416)
            return false
        }
        val end = if (request.rangeEnd < 0 || request.rangeEnd >= size) {
            size - 1
        } else {
            request.rangeEnd
        }
        if (end < start) {
            writeHead(out, 416)
            return false
        }
        val length = end - start + 1
        val contentRange = if (wrongContentRange) {
            "bytes $start-$end/${size + 1}"
        } else {
            "bytes $start-$end/$size"
        }
        val declared = if (wrongContentLength) {
            (length - CONTENT_LENGTH_LIE).coerceAtLeast(1)
        } else {
            length
        }
        writeHead(
            out,
            206,
            listOf(
                "Content-Range" to contentRange,
                "Content-Type" to "application/octet-stream",
            ),
            declared,
        )
        return writeBody(out, content, start.toInt(), (end + 1).toInt(), profile)
    }

    /**
     * Writes [from, to) of [data] honoring the throttle, stall and hard-stop knobs.
     * Returns true when the stream was cut by the reset offset and needs an RST close.
     */
    private fun writeBody(
        out: OutputStream,
        data: ByteArray,
        from: Int,
        to: Int,
        profile: BodyProfile,
    ): Boolean {
        var position = from
        var sent = 0
        var stalled = false
        val stopAt = minStopOffset(profile)
        while (position < to) {
            if (bytesSent.get() >= failAfterBytesSent) break
            var count = minOf(WRITE_CHUNK.toLong(), (to - position).toLong()).toInt()
            if (stopAt >= 0) {
                val remaining = stopAt - sent
                if (remaining <= 0) break
                count = minOf(count.toLong(), remaining).toInt()
            }
            if (count <= 0) break
            if (profile.corrupt) {
                val slice = data.copyOfRange(position, position + count)
                for (i in slice.indices) {
                    val absolute = position + i.toLong()
                    if (corruptOnceRanges.any { absolute in it }) {
                        slice[i] = (slice[i].toInt() xor 0xFF).toByte()
                    }
                }
                out.write(slice)
            } else {
                out.write(data, position, count)
            }
            out.flush()
            position += count
            sent += count
            bytesSent.addAndGet(count.toLong())
            if (!stalled && profile.stallAfterBytes >= 0 && sent >= profile.stallAfterBytes) {
                stalled = true
                sleepMs(profile.stallMs)
            }
            if (bytesPerSecond > 0) {
                sleepMs(maxOf(1L, count * 1000L / bytesPerSecond))
            }
        }
        return profile.resetAfterBytes >= 0 && sent >= profile.resetAfterBytes
    }

    private fun minStopOffset(profile: BodyProfile): Long {
        var best = -1L
        if (profile.disconnectAfterBytes >= 0) best = profile.disconnectAfterBytes
        if (profile.resetAfterBytes >= 0 && (best < 0 || profile.resetAfterBytes < best)) {
            best = profile.resetAfterBytes
        }
        return best
    }

    private fun writeHead(
        out: OutputStream,
        status: Int,
        headers: List<Pair<String, String>> = emptyList(),
        contentLength: Long? = null,
    ) {
        out.write("HTTP/1.1 $status ${reasonPhrase(status)}\r\n".toByteArray(StandardCharsets.ISO_8859_1))
        headers.forEach { (name, value) ->
            out.write("$name: $value\r\n".toByteArray(StandardCharsets.ISO_8859_1))
        }
        if (contentLength != null) {
            out.write("Content-Length: $contentLength\r\n".toByteArray(StandardCharsets.ISO_8859_1))
        }
        out.write("Connection: close\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
        out.flush()
    }

    private fun reasonPhrase(status: Int): String = when (status) {
        200 -> "OK"
        206 -> "Partial Content"
        416 -> "Range Not Satisfiable"
        408 -> "Request Timeout"
        425 -> "Too Early"
        429 -> "Too Many Requests"
        500 -> "Internal Server Error"
        else -> "Status"
    }

    private fun sleepMs(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private companion object {
        const val WRITE_CHUNK = 16 * 1024
        const val MAX_HEAD_BYTES = 16 * 1024
        const val CONTENT_LENGTH_LIE = 16L
        val RANGE_HEADER = Regex("""bytes=(\d+)-(\d*)""")
        val HTML_BODY = "<html><body>sign in to continue</body></html>"
    }
}
