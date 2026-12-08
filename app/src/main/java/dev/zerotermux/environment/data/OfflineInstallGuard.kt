package dev.zerotermux.environment.data

import dev.zerotermux.download.NetworkState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** How long an install may sit paused on a dead network before it is stopped for good. */
internal const val OFFLINE_INSTALL_LIMIT_MS = 30 * 60 * 1000L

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
