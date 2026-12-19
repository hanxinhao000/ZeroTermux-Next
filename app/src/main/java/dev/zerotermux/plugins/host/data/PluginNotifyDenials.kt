package dev.zerotermux.plugins.host.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The plugins whose last `notify` call was refused because notifications are off for the app.
 * A script only sees the refusal as an error; this is how the interface can tell the person
 * which plugin was blocked and send them to the system setting. A later notification that
 * goes through clears the plugin again.
 */
internal object PluginNotifyDenials {
    private val state = MutableStateFlow<Set<String>>(emptySet())
    val plugins: StateFlow<Set<String>> = state.asStateFlow()

    fun denied(pluginId: String) {
        state.value = state.value + pluginId
    }

    fun delivered(pluginId: String) {
        state.value = state.value - pluginId
    }
}
