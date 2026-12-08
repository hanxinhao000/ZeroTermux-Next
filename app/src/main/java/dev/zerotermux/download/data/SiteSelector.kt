package dev.zerotermux.download.data

import dev.zerotermux.download.DownloadSite
import dev.zerotermux.download.SiteSelection
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * Asks both download sites for the same small file (the catalog signature by default) and
 * keeps the first answer that arrives, so catalog refreshes follow whichever site is
 * fastest or the only one still reachable.
 */
internal class SiteSelector(
    private val sites: List<DownloadSite> = DownloadSite.ALL,
    private val allowInsecureHttp: Boolean = false,
    private val connectTimeoutMs: Int = 10_000,
    private val readTimeoutMs: Int = 30_000,
    private val maxContentBytes: Int = 256 * 1024,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    /**
     * Returns the first site's content for [path], or [SiteSelection.Unreachable] when every
     * site fails. A non-200 answer or a body over [maxContentBytes] counts as a failure.
     */
    suspend fun probe(path: String = "catalog.json.sig"): SiteSelection {
        val usable = sites.filter {
            allowInsecureHttp || it.rootUrl.startsWith("https://", ignoreCase = true)
        }
        if (usable.isEmpty() || path.isBlank()) return SiteSelection.Unreachable
        return withContext(dispatcher) {
            coroutineScope {
                val pending = usable
                    .map { site -> async { site to fetch(site, path) } }
                    .toMutableList()
                while (pending.isNotEmpty()) {
                    val (index, pair) = select<Pair<Int, Pair<DownloadSite, ByteArray?>>> {
                        pending.forEachIndexed { i, deferred ->
                            deferred.onAwait { i to it }
                        }
                    }
                    pending.removeAt(index)
                    val (site, content) = pair
                    if (content != null) {
                        pending.forEach { it.cancel() }
                        return@coroutineScope SiteSelection.Found(site, content)
                    }
                }
                SiteSelection.Unreachable
            }
        }
    }

    /**
     * Bytes of [path] fetched from [site] alone; null when the site fails, refuses http without
     * [allowInsecureHttp], or answers with a non-200 or an over-cap body. The catalog repository
     * fetches catalog.json and its signature as a pair per site and races the sites itself.
     */
    suspend fun get(site: DownloadSite, path: String): ByteArray? {
        if (!allowInsecureHttp && !site.rootUrl.startsWith("https://", ignoreCase = true)) return null
        return withContext(dispatcher) { fetch(site, path) }
    }

    private suspend fun fetch(site: DownloadSite, path: String): ByteArray? {
        val conn = openConnection(site, path) ?: return null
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

    private fun openConnection(site: DownloadSite, path: String): HttpURLConnection? {
        val url = site.rootUrl.removeSuffix("/") + "/" + path.removePrefix("/")
        return try {
            (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
            }
        } catch (e: IOException) {
            null
        } catch (e: ClassCastException) {
            // openConnection() only yields HttpURLConnection for http(s) URLs.
            null
        }
    }

    /** The blocking half of [fetch]: status check, scheme check, capped body read. */
    private fun readResponse(conn: HttpURLConnection): ByteArray? = try {
        if (conn.responseCode != 200) return null
        if (!allowInsecureHttp && !conn.url.protocol.equals("https", ignoreCase = true)) return null
        readCapped(conn)
    } catch (e: IOException) {
        null
    }

    /** Reads the body but gives up past [maxContentBytes]; the signature file is tiny. */
    private fun readCapped(conn: HttpURLConnection): ByteArray? {
        if (conn.contentLengthLong > maxContentBytes) return null
        val out = ByteArrayOutputStream()
        var total = 0
        conn.inputStream.use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxContentBytes) return null
                out.write(buffer, 0, read)
            }
        }
        return out.toByteArray()
    }
}
