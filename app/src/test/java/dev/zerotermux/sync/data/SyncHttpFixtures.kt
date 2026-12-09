package dev.zerotermux.sync.data

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A minimal HTTP/1.1 server for sync store tests, on [ServerSocket] like the downloader's
 * fixture so the classpath needs no jdk.httpserver module. It answers the two transports the
 * stores speak: WebDAV (MKCOL/PROPFIND/GET/PUT over an in-memory file map) and the Workers
 * protocol (GET/HEAD/PUT on `/v1/<object>` with `X-Sync-*` headers). [expectedAuth], when set,
 * must match the request's Authorization header or every answer is 401.
 */
internal class SyncTestServer : Closeable {

    class Request(
        val method: String,
        val path: String,
        val authorization: String?,
        val body: ByteArray,
    )

    /** path -> bytes for GET/PROPFIND/PUT; Workers mode keeps its own version stamps. */
    private val files = mutableMapOf<String, ByteArray>()
    private val modifiedAt = mutableMapOf<String, Long>()
    private val versions = mutableMapOf<String, Int>()
    private val etags = mutableMapOf<String, String>()
    private val collections = mutableSetOf<String>()

    val requests = CopyOnWriteArrayList<Request>()

    /** Set to answer every request with this status before touching the file map. */
    @Volatile var forcedStatus = 0

    /** The Authorization header value requests must carry; null accepts anything. */
    @Volatile var expectedAuth: String? = null

    /** WebDAV mode answers MKCOL/PROPFIND; Workers mode answers the /v1 API. */
    @Volatile var webdav = true

    /**
     * Workers mode only: when set, every request is answered with this error kind — the same
     * `X-Sync-Error` header and `{"error": ...}` body the real Worker sends.
     */
    @Volatile var workersError: String? = null

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    val port: Int get() = serverSocket?.localPort ?: -1
    val base: String get() = "http://127.0.0.1:$port"

    fun start(): SyncTestServer {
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
                Thread({ handle(client) }, "sync-test-conn")
                    .apply { isDaemon = true }
                    .start()
            }
        }, "sync-test-accept").apply {
            isDaemon = true
            start()
        }
        return this
    }

    override fun close() {
        running.set(false)
        try {
            serverSocket?.close()
        } catch (e: IOException) {
        }
        acceptThread?.join(2_000)
    }

    /** Puts [data] at [path] directly, bypassing HTTP, for arranging remote state. */
    fun putFile(path: String, data: ByteArray, modifiedAtMs: Long = System.currentTimeMillis()) {
        files[path] = data
        modifiedAt[path] = modifiedAtMs
        versions[path] = (versions[path] ?: 0) + 1
        etags[path] = "\"etag-${versions[path]}\""
    }

    /** The precondition headers a PUT carries, shared by both protocol modes. */
    private fun preconditionFailed(request: Head): Boolean {
        val exists = files.containsKey(request.path)
        if (request.headers["if-none-match"] == "*" && exists) return true
        val ifMatch = request.headers["if-match"]
        if (ifMatch != null) {
            val current = when {
                webdav -> etags[request.path]
                else -> versions[request.path]?.toString()
            }
            if (ifMatch == "*") return !exists
            return !exists || current == null || current != ifMatch
        }
        return false
    }

    private fun handle(client: Socket) {
        try {
            client.soTimeout = 15_000
            val request = readRequest(client) ?: return
            respond(client, request)
        } catch (e: IOException) {
            // The client went away; assertions cover the outcomes.
        } finally {
            try {
                client.close()
            } catch (e: IOException) {
            }
        }
    }

    private data class Head(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    private fun readRequest(client: Socket): Head? {
        val input = client.getInputStream()
        val buffer = ByteArray(4096)
        val accumulated = ByteArrayOutputStream()
        val marker = "\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1)
        var headerEnd = -1
        // Headers and body can arrive in one segment, so the marker is searched anywhere in
        // what has been read, not only at the tail; bytes past it are already body.
        while (accumulated.size() < 16 * 1024) {
            val read = input.read(buffer)
            if (read < 0) return null
            accumulated.write(buffer, 0, read)
            headerEnd = indexOf(accumulated.toByteArray(), marker)
            if (headerEnd >= 0) break
        }
        if (headerEnd < 0) return null
        val all = accumulated.toByteArray()
        val text = String(all, 0, headerEnd, StandardCharsets.ISO_8859_1)
        val lines = text.split("\r\n")
        val parts = lines.firstOrNull()?.split(" ") ?: return null
        if (parts.size < 2) return null
        val headers = mutableMapOf<String, String>()
        var contentLength = 0
        for (line in lines.drop(1)) {
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val name = line.substring(0, colon).trim().lowercase()
            val value = line.substring(colon + 1).trim()
            headers[name] = value
            if (name == "content-length") contentLength = value.toIntOrNull() ?: 0
        }
        val body = ByteArray(contentLength)
        val buffered = minOf(all.size - (headerEnd + marker.size), contentLength)
        if (buffered > 0) {
            System.arraycopy(all, headerEnd + marker.size, body, 0, buffered)
        }
        var offset = buffered
        while (offset < contentLength) {
            val read = input.read(body, offset, contentLength - offset)
            if (read < 0) break
            offset += read
        }
        return Head(parts[0], parts[1], headers, body.copyOf(offset))
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty() || haystack.size < needle.size) return -1
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun respond(client: Socket, request: Head) {
        val out = client.getOutputStream()
        requests += Request(
            method = request.method,
            path = request.path,
            authorization = request.headers["authorization"],
            body = request.body,
        )
        if (forcedStatus > 0) {
            writeHead(out, forcedStatus)
            return
        }
        if (expectedAuth != null && request.headers["authorization"] != expectedAuth) {
            writeHead(out, 401)
            return
        }
        if (webdav) webdav(out, request) else workers(out, request)
    }

    private fun workerError(out: OutputStream, kind: String) {
        val status = when (kind) {
            "unauthorized" -> 401
            "not_found" -> 404
            "method_not_allowed" -> 405
            else -> 500
        }
        val body = "{\"error\":\"$kind\"}".toByteArray(StandardCharsets.UTF_8)
        writeHead(
            out, status,
            headers = listOf("X-Sync-Error" to kind, "Content-Type" to "application/json"),
            contentLength = body.size.toLong(),
        )
        out.write(body)
        out.flush()
    }

    private fun webdav(out: OutputStream, request: Head) {
        when (request.method) {
            "MKCOL" -> {
                if (collections.add(request.path)) writeHead(out, 201) else writeHead(out, 405)
            }
            "PROPFIND" -> {
                val data = files[request.path]
                if (data == null) {
                    writeHead(out, 404)
                } else {
                    val xml = propfindXml(request.path, data)
                    writeHead(out, 207, listOf("Content-Type" to "application/xml"), xml.size.toLong())
                    out.write(xml)
                }
            }
            "GET" -> {
                val data = files[request.path]
                if (data == null) {
                    writeHead(out, 404)
                } else {
                    writeHead(
                        out, 200,
                        headers = listOfNotNull(etags[request.path]?.let { "ETag" to it }),
                        contentLength = data.size.toLong(),
                    )
                    out.write(data)
                }
            }
            "PUT" -> {
                if (preconditionFailed(request)) {
                    writeHead(out, 412)
                    return
                }
                files[request.path] = request.body
                modifiedAt[request.path] = System.currentTimeMillis()
                versions[request.path] = (versions[request.path] ?: 0) + 1
                etags[request.path] = "\"etag-${versions[request.path]}\""
                writeHead(out, 201)
            }
            else -> writeHead(out, 405)
        }
    }

    private fun propfindXml(path: String, data: ByteArray): ByteArray {
        val modified = modifiedAt[path] ?: System.currentTimeMillis()
        val date = DateTimeFormatter.RFC_1123_DATE_TIME.format(
            Instant.ofEpochMilli(modified).atOffset(ZoneOffset.UTC),
        )
        val xml = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<D:multistatus xmlns:D=\"DAV:\">" +
            "<D:response><D:href>$path</D:href>" +
            "<D:propstat><D:prop>" +
            "<D:resourcetype/><D:getcontentlength>${data.size}</D:getcontentlength>" +
            "<D:getlastmodified>$date</D:getlastmodified>" +
            "</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>" +
            "</D:response></D:multistatus>"
        return xml.toByteArray(StandardCharsets.UTF_8)
    }

    private fun workers(out: OutputStream, request: Head) {
        workersError?.let { return workerError(out, it) }
        // The worker base URL may carry a path prefix ("/worker/v1/config"), so the object
        // name is whatever follows the last "/v1/" segment.
        val name = request.path.substringAfterLast("/v1/")
        if (name != "config" && name != "keys") {
            writeHead(out, 404)
            return
        }
        when (request.method) {
            "GET", "HEAD" -> {
                val data = files[request.path]
                if (data == null) {
                    writeHead(out, 404)
                } else {
                    val headers = listOf(
                        "X-Sync-Version" to (versions[request.path] ?: 0).toString(),
                        "X-Sync-Modified-At" to (modifiedAt[request.path] ?: 0L).toString(),
                        "X-Sync-Size" to data.size.toString(),
                        "Content-Type" to "application/octet-stream",
                    )
                    writeHead(out, 200, headers, if (request.method == "GET") data.size.toLong() else null)
                    if (request.method == "GET") out.write(data)
                }
            }
            "PUT" -> {
                if (preconditionFailed(request)) {
                    writeHead(out, 412)
                    return
                }
                files[request.path] = request.body
                modifiedAt[request.path] = System.currentTimeMillis()
                versions[request.path] = (versions[request.path] ?: 0) + 1
                writeHead(out, 200)
            }
            else -> writeHead(out, 405)
        }
    }

    private fun writeHead(
        out: OutputStream,
        status: Int,
        headers: List<Pair<String, String>> = emptyList(),
        contentLength: Long? = null,
    ) {
        out.write("HTTP/1.1 $status ${reason(status)}\r\n".toByteArray(StandardCharsets.ISO_8859_1))
        headers.forEach { (name, value) ->
            out.write("$name: $value\r\n".toByteArray(StandardCharsets.ISO_8859_1))
        }
        if (contentLength != null) {
            out.write("Content-Length: $contentLength\r\n".toByteArray(StandardCharsets.ISO_8859_1))
        }
        out.write("Connection: close\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
        out.flush()
    }

    private fun reason(status: Int): String = when (status) {
        200 -> "OK"
        201 -> "Created"
        204 -> "No Content"
        401 -> "Unauthorized"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        407 -> "Proxy Authentication Required"
        500 -> "Internal Server Error"
        207 -> "Multi-Status"
        412 -> "Precondition Failed"
        else -> "Status"
    }
}
