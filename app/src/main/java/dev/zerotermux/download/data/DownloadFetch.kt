package dev.zerotermux.download.data

import dev.zerotermux.download.DownloadRequest
import dev.zerotermux.download.DownloadResult
import dev.zerotermux.download.DownloadSite
import dev.zerotermux.download.DownloadUrl
import dev.zerotermux.download.NetworkState
import dev.zerotermux.download.parseDownloadUrl
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Maps a catalog `url` (a site-relative path or a full https address) to the sites to try
 * and the path to request, or null when the address cannot be used at all. A relative path
 * is fetched from every configured site so segments can split across them; an absolute URL
 * pins its own host.
 */
internal fun resolveDownloadTarget(url: String, sites: List<DownloadSite>): Pair<List<DownloadSite>, String>? =
    when (val parsed = parseDownloadUrl(url)) {
        is DownloadUrl.Absolute -> listOf(parsed.site) to parsed.path
        is DownloadUrl.SitePath -> sites to parsed.path
        null -> null
    }

/**
 * Runs one [request] into [target] to completion through [SegmentedDownloader], reporting
 * (downloaded, total) bytes through [onProgress]. On cancellation the session is stopped
 * and drained before the exception propagates, so no worker keeps writing after the caller
 * has moved on; the partial file stays for a later resume.
 */
internal suspend fun fetchDownload(
    sites: List<DownloadSite>,
    request: DownloadRequest,
    target: File,
    networkState: StateFlow<NetworkState>?,
    onProgress: (Long, Long) -> Unit = { _, _ -> },
): DownloadResult {
    val downloader = SegmentedDownloader(sites = sites, networkState = networkState)
    val session = downloader.download(request, target)
    return coroutineScope {
        val progress = launch {
            session.progress.collect { onProgress(it.downloadedBytes, it.totalBytes) }
        }
        try {
            session.await()
        } catch (e: CancellationException) {
            session.cancel()
            // Let the workers drain before the caller reports itself stopped, so nothing
            // keeps writing after the download directory has been removed.
            runCatching { withContext(NonCancellable) { session.await() } }
            throw e
        } finally {
            progress.cancel()
        }
    }
}
