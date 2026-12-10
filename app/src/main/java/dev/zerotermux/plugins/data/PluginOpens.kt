package dev.zerotermux.plugins.data

import dev.zerotermux.plugins.openablePluginUri
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/**
 * Open links plugin script responses asked for — `"open"` on any final response or on a
 * service event line. Values arrive already filtered through [openablePluginUri]; the
 * interface collects [requests], asks the person to confirm, then opens the address with
 * the system's handler. Emission never suspends: callers sit on script reader threads.
 */
internal object PluginOpens {
    private val _requests = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val requests: SharedFlow<String> = _requests

    fun emit(uri: String?) {
        val allowed = openablePluginUri(uri) ?: return
        _requests.tryEmit(allowed)
    }
}
