package dev.zerotermux.download.data

import dev.zerotermux.download.DownloadResult
import dev.zerotermux.download.DownloadSite
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay

/** Per-download shared state: site rotation, abort flags and the live connection set. */
internal class DownloadControl(
    val sites: List<DownloadSite>,
    val allowInsecureHttp: Boolean,
    val connectTimeoutMs: Int,
    val readTimeoutMs: Int,
) {
    val cancelled = AtomicBoolean(false)
    val streamFallback = AtomicBoolean(false)
    val inStreamPhase = AtomicBoolean(false)
    val failed = AtomicReference<DownloadResult?>(null)
    val activeWorkers = AtomicInteger(0)
    val siteCursor = AtomicInteger(0)
    val lastError = AtomicReference<String?>(null)
    val networkAvailable = AtomicBoolean(true)
    val epoch = AtomicLong(0)
    @Volatile
    var restoreDeferred = CompletableDeferred(Unit)
    /** Live connections tagged with the epoch that opened them. */
    private val connections = ConcurrentHashMap<HttpURLConnection, Long>()
    private val noRangeSites = ConcurrentHashMap.newKeySet<DownloadSite>()
    private val refusedSites = ConcurrentHashMap<DownloadSite, Int>()

    /** Stop everything, in either phase. */
    fun stopped() = cancelled.get() || failed.get() != null

    /** Ranged workers also stop once the download drops to a single stream. */
    fun rangedStopped() = stopped() || streamFallback.get()

    fun allows(url: URL) = allowInsecureHttp || url.protocol.equals("https", ignoreCase = true)

    fun track(conn: HttpURLConnection) {
        connections[conn] = epoch.get()
    }

    fun untrack(conn: HttpURLConnection) {
        connections.remove(conn)
    }

    /** Terminal events drop every connection, whenever it was opened. */
    fun closeConnections() {
        connections.keys.forEach { runCatching { it.disconnect() } }
    }

    /**
     * A network event drops only connections opened before it. A connection tracked
     * after the epoch bump already belongs to the new network; killing it would send
     * its worker into a full backoff with no epoch change left to wake it.
     */
    fun closeStaleConnections() {
        val current = epoch.get()
        connections.forEach { (conn, openedEpoch) ->
            if (openedEpoch < current) runCatching { conn.disconnect() }
        }
    }

    fun cancel() {
        cancelled.set(true)
        epoch.incrementAndGet()
        // Workers parked in awaitNetwork must wake to see the stop.
        restoreDeferred.complete(Unit)
        closeConnections()
    }

    fun fail(result: DownloadResult) {
        failed.compareAndSet(null, result)
        epoch.incrementAndGet()
        restoreDeferred.complete(Unit)
        closeConnections()
    }

    fun noteRangeIgnored(site: DownloadSite) {
        noRangeSites.add(site)
    }

    fun siteNoRange(site: DownloadSite) = site in noRangeSites

    /** A 4xx answer means the site cannot serve this file; never pick it again. */
    fun noteRefused(site: DownloadSite, code: Int) {
        refusedSites[site] = code
        lastError.set("$site: HTTP $code")
    }

    fun siteRefused(site: DownloadSite) = refusedSites.containsKey(site)

    fun allSitesRefused() = sites.all { siteRefused(it) }

    /** Failure text for the all-refused case, naming the status codes seen. */
    fun allRefusedMessage(): String {
        val codes = sites.mapNotNull { refusedSites[it] }.distinct().sorted().joinToString(", ")
        return if (codes.isEmpty()) {
            "every download site refused the file"
        } else {
            "every download site refused the file ($codes)"
        }
    }

    fun noteTransientError(site: DownloadSite, error: Exception) {
        lastError.set("$site: ${error.message ?: error.javaClass.simpleName}")
    }

    /** Network went away: pause workers and drop every open connection. */
    fun noteOffline() {
        networkAvailable.set(false)
        restoreDeferred = CompletableDeferred()
        epoch.incrementAndGet()
        closeConnections()
    }

    /** Network is back: wake everyone parked in [awaitNetwork]. */
    fun noteOnline() {
        networkAvailable.set(true)
        epoch.incrementAndGet()
        restoreDeferred.complete(Unit)
        closeStaleConnections()
    }

    /** The network itself changed: rebuild every connection without a backoff wait. */
    fun noteNetworkChanged() {
        epoch.incrementAndGet()
        closeStaleConnections()
    }

    /** Suspends while the network is reported unavailable; a stop ends the wait. */
    suspend fun awaitNetwork() {
        while (!networkAvailable.get() && !stopped()) {
            restoreDeferred.await()
        }
    }

    /**
     * Sleeps out a retry delay in small slices so cancel, a network event, a stall
     * failure or — for ranged workers — the switch to the single stream wakes the
     * worker immediately instead of after the whole backoff.
     */
    suspend fun sleepBackoff(delayMs: Long, epochAtStart: Long, wakeOnFallback: Boolean = false) {
        var remaining = delayMs
        while (remaining > 0) {
            if (stopped() || epoch.get() != epochAtStart || !networkAvailable.get() ||
                (wakeOnFallback && streamFallback.get())
            ) {
                return
            }
            val slice = minOf(remaining, BACKOFF_WAKE_MS)
            delay(slice)
            remaining -= slice
        }
    }

    /** Round-robin site pick; retries pass the failed site as [exclude] to switch sites. */
    fun pickSite(exclude: DownloadSite?, ranged: Boolean): DownloadSite? {
        val candidates = sites.filter { site ->
            !siteRefused(site) && !(ranged && siteNoRange(site))
        }
        if (candidates.isEmpty()) return null
        val start = siteCursor.getAndIncrement()
        val ordered = (0 until candidates.size).map { candidates[(start + it) % candidates.size] }
        return ordered.firstOrNull { it != exclude } ?: ordered.first()
    }
}

private const val BACKOFF_WAKE_MS = 50L
