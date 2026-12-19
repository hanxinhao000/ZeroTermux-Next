package dev.zerotermux.app

import dev.zerotermux.plugins.data.PluginHosts
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Whether the app's activity is on screen. A request that needs the person is asked in the
 * app while it is, and by notification while it is not.
 */
internal object AppForeground {
    private val state = MutableStateFlow(false)
    val visible: StateFlow<Boolean> = state.asStateFlow()

    fun set(visible: Boolean) {
        state.value = visible
        PluginHosts.programs?.setForeground(visible)
    }
}
