package dev.zerotermux.environment.data

import dev.zerotermux.download.NetworkState
import dev.zerotermux.environment.RootfsInstall
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** How long an install may sit paused on a dead network before it is stopped for good. */
internal const val OFFLINE_INSTALL_LIMIT_MS = 30 * 60 * 1000L

/**
 * How long a download may report the same byte count before the install is stopped. Longer
 * than the downloader's own per-attempt stall window so one retry cycle never trips it,
 * shorter than the offline limit so a half-connected network does not hang for half an hour.
 */
internal const val STALLED_DOWNLOAD_LIMIT_MS = 15 * 60 * 1000L

/**
 * Runs [onOfflineTimeout] when [networkState] reports unavailable for [limitMs] straight;
 * every new emission restarts the wait, so a flap never triggers it. The collector lives on
 * [scope] for as long as the process does.
 */
internal fun watchOfflineInstallLimit(
    networkState: StateFlow<NetworkState>?,
    scope: CoroutineScope,
    limitMs: Long,
    onOfflineTimeout: suspend () -> Unit,
) {
    val flow = networkState ?: return
    scope.launch {
        var timer: Job? = null
        flow.collect { state ->
            timer?.cancel()
            timer = if (state.available) {
                null
            } else {
                launch {
                    delay(limitMs)
                    onOfflineTimeout()
                }
            }
        }
    }
}

/**
 * Runs [onStalled] for every environment id whose Download phase reports the same
 * [RootfsInstall.Installing.downloadedBytes] for [stallLimitMs] straight. [NetworkState]
 * cannot see a half-connected Wi-Fi that still claims to be up while blackholing every
 * packet — the offline watcher above never fires and the download retries forever at
 * 0 B/s. Every new byte count restarts that environment's wait; leaving the Download
 * phase disarms it. The collector lives on [scope] for the process lifetime.
 */
internal fun watchStalledDownloads(
    states: StateFlow<Map<Long, RootfsInstall>>,
    scope: CoroutineScope,
    stallLimitMs: Long,
    onStalled: suspend (Long) -> Unit,
) {
    scope.launch {
        val timers = HashMap<Long, Job>()
        val seen = HashMap<Long, Long>()
        fun disarm(id: Long) {
            timers.remove(id)?.cancel()
            seen.remove(id)
        }
        states.collect { map ->
            val downloading = map.mapNotNull { (id, state) ->
                (state as? RootfsInstall.Installing)
                    ?.takeIf { it.phase == RootfsInstall.Phase.Download }
                    ?.let { id to it.downloadedBytes }
            }.toMap()
            // An install that reached Unpack/Setup or ended loses its stall timer.
            (timers.keys - downloading.keys).forEach(::disarm)
            downloading.forEach { (id, downloaded) ->
                if (seen[id] != downloaded) {
                    seen[id] = downloaded
                    timers[id]?.cancel()
                    timers[id] = launch {
                        delay(stallLimitMs)
                        timers.remove(id)
                        seen.remove(id)
                        onStalled(id)
                    }
                }
            }
        }
    }
}
