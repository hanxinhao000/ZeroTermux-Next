package dev.zerotermux.download.data

import dev.zerotermux.download.DownloadResult
import dev.zerotermux.download.DownloadSite
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.URL

/** Internal stop signal: cancel or a terminal failure already recorded. */
internal class AbortDownload : Exception()

/** The server answered a Range request with a plain 200 instead of 206. */
internal class RangeNotHonored : Exception()

/** A response that must not reach the file: bad range, wrong length or an HTML page. */
internal class ValidationFailed(message: String) : IOException(message)

/** Retryable HTTP status (408, 425, 429, or 5xx) that is not an IOException by itself. */
internal class TransientHttp(message: String) : IOException(message)

/** How a non-success HTTP response is handled; segmented downloads, the single-stream fallback and catalog fetches share it. */
internal enum class HttpErrorKind {
    /** Temporary: retry with backoff. */
    Transient,
    /** The site refuses this request: leave the site out. */
    SiteRefused,
    /** Anything else, such as an unexpected redirect status. */
    Other,
}

/**
 * Classifies a non-success status by RFC 9110 and common CDN behaviour: 408 Request Timeout
 * (RFC 9110 15.5.9, the same request may be repeated), 425 Too Early (RFC 8470 5.2, retry on a
 * new connection), 429 Too Many Requests (RFC 6585 4) and every 5xx are temporary; other 4xx
 * mean the site will not serve the file.
 */
internal fun classifyHttpError(code: Int): HttpErrorKind = when (code) {
    408, 425, 429, in 500..599 -> HttpErrorKind.Transient
    in 400..499 -> HttpErrorKind.SiteRefused
    else -> HttpErrorKind.Other
}

private fun throwHttpFailure(code: Int): Nothing = when (classifyHttpError(code)) {
    HttpErrorKind.Transient -> throw TransientHttp("HTTP $code")
    HttpErrorKind.SiteRefused -> throw SiteRefused(code)
    HttpErrorKind.Other -> throw PermanentFailure(DownloadResult.IoError("HTTP $code"))
}

/** A failure that ends the download; [result] is the terminal outcome. */
internal class PermanentFailure(val result: DownloadResult) : Exception()

/** The site answered a definitive client error; it cannot serve this file at all. */
internal class SiteRefused(val code: Int) : Exception()

/** One HTTP Range request for the segment's remaining bytes; throws on any problem. */
internal suspend fun fetchRange(
    control: DownloadControl,
    ctx: DownloadContext,
    site: DownloadSite,
    segment: DownloadSegment,
) {
    val from = segment.start + segment.done.get()
    if (from >= segment.endExclusive) return
    val conn = openConnection(
        control,
        ctx.request.path,
        site,
        "bytes=$from-${segment.endExclusive - 1}",
    ) { segment.activeConn = it }
    try {
        when (conn.responseCode) {
            206 -> {
                validateRangeResponse(conn, from, segment.endExclusive - 1, ctx.request.size)
                copyRange(control, ctx, conn, segment, from)
            }
            200 -> throw RangeNotHonored()
            else -> throwHttpFailure(conn.responseCode)
        }
    } finally {
        segment.activeConn = null
        control.untrack(conn)
        runCatching { conn.disconnect() }
    }
}

/** A 206 must carry a Content-Range matching the request and the file size, and never HTML. */
internal fun validateRangeResponse(
    conn: HttpURLConnection,
    from: Long,
    toInclusive: Long,
    size: Long,
) {
    val header = conn.getHeaderField("Content-Range")
        ?: throw ValidationFailed("missing Content-Range")
    val match = CONTENT_RANGE.find(header)
        ?: throw ValidationFailed("unparseable Content-Range: $header")
    val start = match.groupValues[1].toLong()
    val end = match.groupValues[2].toLong()
    val total = match.groupValues[3].toLong()
    if (start != from || end != toInclusive || total != size) {
        throw ValidationFailed(
            "Content-Range $header does not match bytes=$from-$toInclusive/$size",
        )
    }
    rejectHtml(conn)
    val length = conn.contentLengthLong
    if (length >= 0 && length != toInclusive - from + 1) {
        throw ValidationFailed("Content-Length $length does not match the range")
    }
}

/** A whole-file 200 must declare Content-Length equal to the expected size, and never HTML. */
internal fun validateStreamResponse(conn: HttpURLConnection, size: Long) {
    if (conn.contentLengthLong != size) {
        throw ValidationFailed(
            "Content-Length ${conn.contentLengthLong} does not match size $size",
        )
    }
    rejectHtml(conn)
}

/** A text/html body is a sign-in or error page, never the file; fail before writing. */
internal fun rejectHtml(conn: HttpURLConnection) {
    val type = conn.getHeaderField("Content-Type") ?: return
    if (type.startsWith("text/html", ignoreCase = true)) {
        throw ValidationFailed("server returned a web page instead of the file")
    }
}

internal fun copyRange(
    control: DownloadControl,
    ctx: DownloadContext,
    conn: HttpURLConnection,
    segment: DownloadSegment,
    from: Long,
) {
    var received = 0L
    conn.inputStream.use { input ->
        RandomAccessFile(ctx.partFile, "rw").use { raf ->
            raf.seek(from)
            val buffer = ByteArray(IO_BUFFER_BYTES)
            while (true) {
                if (control.rangedStopped()) throw AbortDownload()
                if (segment.dead) return
                // endExclusive may shrink when the tail split fires; never write past it.
                val limit = segment.endExclusive - (from + received)
                if (limit <= 0) return
                val read = input.read(buffer, 0, minOf(buffer.size.toLong(), limit).toInt())
                if (read < 0) break
                val completedChunks = synchronized(segment.commitLock) {
                    // A tail split may have retired this segment while the socket
                    // read was in flight; a dead segment commits nothing.
                    if (segment.dead) return
                    try {
                        raf.write(buffer, 0, read)
                    } catch (e: IOException) {
                        throw PermanentFailure(
                            DownloadResult.IoError("cannot write ${ctx.partFile.path}: ${e.message}"),
                        )
                    }
                    received += read
                    segment.done.addAndGet(read.toLong())
                    ctx.totalDownloaded.addAndGet(read.toLong())
                    ctx.chunkTracker?.addWritten(from + received - read, read) ?: emptyList()
                }
                completedChunks.forEach { ctx.chunkTracker?.verify(it) }
                emitProgress(ctx, control)
                maybePersist(control, ctx)
            }
        }
    }
    if (control.rangedStopped()) throw AbortDownload()
    if (segment.dead) return
    if (from + received < segment.endExclusive) {
        throw IOException("short read: got $received of ${segment.endExclusive - from} bytes")
    }
}

internal suspend fun streamAttempt(control: DownloadControl, ctx: DownloadContext, site: DownloadSite) {
    ctx.streamDone.set(0)
    val conn = openConnection(control, ctx.request.path, site, range = null)
    try {
        when (conn.responseCode) {
            200 -> {
                validateStreamResponse(conn, ctx.request.size)
                copyStream(control, ctx, conn)
            }
            else -> throwHttpFailure(conn.responseCode)
        }
    } finally {
        control.untrack(conn)
        runCatching { conn.disconnect() }
    }
}

internal fun copyStream(control: DownloadControl, ctx: DownloadContext, conn: HttpURLConnection) {
    var received = 0L
    conn.inputStream.use { input ->
        RandomAccessFile(ctx.partFile, "rw").use { raf ->
            raf.seek(0)
            val buffer = ByteArray(IO_BUFFER_BYTES)
            while (true) {
                if (control.stopped()) throw AbortDownload()
                val read = input.read(buffer)
                if (read < 0) break
                try {
                    raf.write(buffer, 0, read)
                } catch (e: IOException) {
                    throw PermanentFailure(
                        DownloadResult.IoError("cannot write ${ctx.partFile.path}: ${e.message}"),
                    )
                }
                received += read
                ctx.streamDone.set(received)
                ctx.streamBestOffset.updateAndGet { maxOf(it, received) }
                ctx.totalDownloaded.addAndGet(read.toLong())
                emitProgress(ctx, control)
                maybePersist(control, ctx)
            }
        }
    }
    if (control.stopped()) throw AbortDownload()
    if (received != ctx.request.size) {
        throw IOException("short read: got $received of ${ctx.request.size} bytes")
    }
}

/**
 * Opens a GET connection and follows redirects itself, checking the scheme of every hop,
 * so a site cannot bounce the download onto a protocol the configuration forbids. The
 * returned connection already has its response; intermediate hops are closed.
 */
internal fun openConnection(
    control: DownloadControl,
    path: String,
    site: DownloadSite,
    range: String?,
    onOpen: (HttpURLConnection) -> Unit = {},
): HttpURLConnection {
    var url = try {
        URL(site.rootUrl.removeSuffix("/") + "/" + path.removePrefix("/"))
    } catch (e: MalformedURLException) {
        throw PermanentFailure(DownloadResult.IoError("bad download URL: ${e.message}"))
    }
    var redirects = 0
    while (true) {
        if (!control.allows(url)) {
            throw PermanentFailure(DownloadResult.IoError("disallowed URL $url"))
        }
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = control.connectTimeoutMs
            readTimeout = control.readTimeoutMs
            // Redirects are followed by the loop below so every hop passes the
            // scheme check; the platform must not swallow them first.
            instanceFollowRedirects = false
            // identity keeps mirrors from gzip-encoding: a compressed body would
            // hide Content-Length and fail the size validation.
            setRequestProperty("Accept-Encoding", "identity")
            if (range != null) setRequestProperty("Range", range)
        }
        control.track(conn)
        // Runs before responseCode so a tail split can already drop a connection
        // that is still waiting for its headers.
        onOpen(conn)
        val code = try {
            conn.responseCode
        } catch (e: IOException) {
            control.untrack(conn)
            conn.disconnect()
            throw e
        } catch (e: RuntimeException) {
            control.untrack(conn)
            conn.disconnect()
            throw e
        }
        if (code !in REDIRECT_CODES) return conn
        val location = conn.getHeaderField("Location")
        control.untrack(conn)
        conn.disconnect()
        if (location.isNullOrBlank() || redirects >= MAX_REDIRECTS) {
            throw IOException("cannot follow redirect to $location")
        }
        redirects++
        url = try {
            URL(url, location)
        } catch (e: MalformedURLException) {
            throw PermanentFailure(DownloadResult.IoError("bad redirect URL: ${e.message}"))
        }
    }
}

private const val IO_BUFFER_BYTES = 256 * 1024
private const val MAX_REDIRECTS = 3
private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
private val CONTENT_RANGE = Regex("""bytes (\d+)-(\d+)/(\d+)""")
