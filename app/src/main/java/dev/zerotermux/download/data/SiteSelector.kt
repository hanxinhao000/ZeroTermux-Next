package dev.zerotermux.download.data

import dev.zerotermux.download.DownloadSite
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * Fetches one small file (the catalog and its signature) from a single download site.
 * The catalog repository races the sites itself and keeps the first verified answer.
 */
internal class SiteSelector(
    private val allowInsecureHttp: Boolean = false,
    private val connectTimeoutMs: Int = 10_000,
    private val readTimeoutMs: Int = 30_000,
    private val maxContentBytes: Int = 256 * 1024,
    private val maxTransientRetries: Int = 2,
    private val retryBaseDelayMs: Long = 200L,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

    /**
     * The outcome of [get]: the fetched bytes, or why the site could not answer. The
     * reason is what a losing or broken site leaves in logcat instead of a bare null.
     */
    sealed interface Fetch {
        data class Bytes(val data: ByteArray) : Fetch
        data class Failed(val reason: String) : Fetch
    }

    /**
     * [path] fetched from [site] alone; [Fetch.Failed] when the site fails, refuses http
     * without [allowInsecureHttp], or answers with a non-200 or an over-cap body. The
     * catalog repository fetches catalog.json and its signature as a pair per site and
     * races the sites itself.
     */
    suspend fun get(site: DownloadSite, path: String): Fetch {
        if (!allowInsecureHttp && !site.rootUrl.startsWith("https://", ignoreCase = true)) {
            return Fetch.Failed("site url is not https")
        }
        return withContext(dispatcher) { fetch(site, path) }
    }

    private sealed interface Attempt {
        data class Done(val result: Fetch) : Attempt
        data class RetryableHttp(val code: Int) : Attempt
    }

    private suspend fun fetch(site: DownloadSite, path: String): Fetch {
        val url = site.rootUrl.removeSuffix("/") + "/" + path.removePrefix("/")
        // A temporary status is retried a few times with doubling waits before the site counts as failed.
        var delayMs = retryBaseDelayMs
        var retries = 0
        while (true) {
            when (val outcome = fetchOnce(url)) {
                is Attempt.Done -> return outcome.result
                is Attempt.RetryableHttp -> {
                    if (retries == maxTransientRetries) return Fetch.Failed("http ${outcome.code}")
                    retries++
                    delay(delayMs)
                    delayMs *= 2
                }
            }
        }
    }

    private suspend fun fetchOnce(url: String): Attempt {
        val conn = try {
            (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
            }
        } catch (e: IOException) {
            return Attempt.Done(Fetch.Failed(e.javaClass.simpleName))
        } catch (e: ClassCastException) {
            // openConnection() only yields HttpURLConnection for http(s) URLs.
            return Attempt.Done(Fetch.Failed("not an http url"))
        }
        return try {
            suspendCancellableCoroutine { continuation ->
                // Coroutine cancellation cannot interrupt a connect or read parked in a
                // timeout wait; disconnecting the socket is what frees a loser of the
                // site race instead of letting it run out the slow site's timeouts.
                continuation.invokeOnCancellation { runCatching { conn.disconnect() } }
                if (continuation.isActive) {
                    continuation.resumeWith(Result.success(readResponse(conn)))
                }
            }
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    /** The blocking half of [fetchOnce]: status check, scheme check, capped body read. */
    private fun readResponse(conn: HttpURLConnection): Attempt = try {
        val code = conn.responseCode
        if (code != 200) {
            return when (classifyHttpError(code)) {
                HttpErrorKind.Transient -> Attempt.RetryableHttp(code)
                HttpErrorKind.SiteRefused, HttpErrorKind.Other ->
                    Attempt.Done(Fetch.Failed("http $code"))
            }
        }
        if (!allowInsecureHttp && !conn.url.protocol.equals("https", ignoreCase = true)) {
            return Attempt.Done(Fetch.Failed("response is not https"))
        }
        Attempt.Done(readCapped(conn))
    } catch (e: IOException) {
        Attempt.Done(Fetch.Failed(e.javaClass.simpleName))
    }

    /** Reads the body but gives up past [maxContentBytes]; the signature file is tiny. */
    private fun readCapped(conn: HttpURLConnection): Fetch {
        if (conn.contentLengthLong > maxContentBytes) {
            return Fetch.Failed("body exceeds $maxContentBytes bytes")
        }
        val out = ByteArrayOutputStream()
        var total = 0
        conn.inputStream.use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxContentBytes) {
                    return Fetch.Failed("body exceeds $maxContentBytes bytes")
                }
                out.write(buffer, 0, read)
            }
        }
        return Fetch.Bytes(out.toByteArray())
    }
}
