package dev.zerotermux.plugins.data

import dev.zerotermux.download.DownloadRequest
import dev.zerotermux.download.DownloadResult
import dev.zerotermux.download.DownloadSite
import dev.zerotermux.download.NetworkState
import dev.zerotermux.download.data.fetchDownload
import dev.zerotermux.download.data.resolveDownloadTarget
import dev.zerotermux.plugins.PluginDownloadFailure
import dev.zerotermux.plugins.PluginDownloadState
import dev.zerotermux.plugins.PluginPackageRequest
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Downloads the `.ztplugin` packages catalog entries point at (doc/runtime.md, Download site
 * and catalog). A finished download waits in [PluginDownloadState.Ready] for the install
 * confirm page; a failure keeps its kind so the page can say what went wrong. Cancelling
 * keeps the partial file, so starting the same plugin again resumes where it stopped.
 */
internal class PluginPackageDownloads(
    private val downloadDir: File,
    private val scope: CoroutineScope,
    private val sites: List<DownloadSite>,
    private val networkState: StateFlow<NetworkState>?,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    fetch: (suspend (List<DownloadSite>, DownloadRequest, File, (Long, Long) -> Unit) -> DownloadResult)? = null,
) {
    private val fetch = fetch ?: { siteList, request, target, onProgress ->
        fetchDownload(siteList, request, target, networkState, onProgress)
    }

    private val _states = MutableStateFlow<Map<String, PluginDownloadState>>(emptyMap())
    val states: StateFlow<Map<String, PluginDownloadState>> = _states
    private val jobs = ConcurrentHashMap<String, Job>()

    /** Starts the download unless this plugin already has one running or waiting for confirm. */
    fun start(request: PluginPackageRequest) {
        val id = request.pluginId
        val current = _states.value[id]
        if (current is PluginDownloadState.Downloading || current is PluginDownloadState.Ready) return
        jobs.remove(id)?.cancel()
        val (siteList, path) = resolveDownloadTarget(request.url, sites)
            ?: return fail(id, PluginDownloadFailure.Unreachable)
        if (siteList.isEmpty()) return fail(id, PluginDownloadFailure.Unreachable)
        downloadDir.mkdirs()
        val target = File(downloadDir, "$id.ztplugin")
        _states.update { it + (id to PluginDownloadState.Downloading(0, request.size)) }
        val job = scope.launch(dispatcher) {
            val download = DownloadRequest(path, request.sha256, request.size, request.chunks)
            val result = try {
                fetch(siteList, download, target) { done, total -> report(id, done, total) }
            } catch (e: CancellationException) {
                _states.update { it - id }
                jobs.remove(id)
                throw e
            }
            jobs.remove(id)
            _states.update { states ->
                when (result) {
                    is DownloadResult.Success ->
                        states + (id to PluginDownloadState.Ready(result.file, request.installScope))
                    is DownloadResult.Cancelled -> states - id
                    is DownloadResult.ChecksumMismatch ->
                        states + (id to PluginDownloadState.Failed(PluginDownloadFailure.Verify))
                    is DownloadResult.InsufficientSpace ->
                        states + (id to PluginDownloadState.Failed(PluginDownloadFailure.Space))
                    is DownloadResult.NoProgress ->
                        states + (id to PluginDownloadState.Failed(PluginDownloadFailure.NoProgress))
                    is DownloadResult.IoError ->
                        states + (id to PluginDownloadState.Failed(PluginDownloadFailure.Failed))
                }
            }
        }
        jobs[id] = job
    }

    /**
     * Stops the running download; its partial file stays for a later resume. The slot is
     * freed here too: a coroutine cancelled before its first dispatch never runs the body,
     * so the in-body cleanup cannot be relied on.
     */
    fun cancel(pluginId: String) {
        jobs.remove(pluginId)?.cancel()
        _states.update { states ->
            if (states[pluginId] is PluginDownloadState.Downloading) states - pluginId else states
        }
    }

    /** Drops the state once the confirm page took the file or the failure was dismissed. */
    fun consume(pluginId: String) {
        jobs.remove(pluginId)?.cancel()
        _states.update { it - pluginId }
    }

    private fun fail(pluginId: String, kind: PluginDownloadFailure) {
        _states.update { it + (pluginId to PluginDownloadState.Failed(kind)) }
    }

    private fun report(pluginId: String, downloaded: Long, total: Long) {
        _states.update { states ->
            val current = states[pluginId] as? PluginDownloadState.Downloading ?: return@update states
            states + (pluginId to current.copy(downloadedBytes = downloaded, totalBytes = total))
        }
    }
}
