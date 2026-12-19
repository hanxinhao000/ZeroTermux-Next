package dev.zerotermux.terminal.data

import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The one-time terminal tips already shown. Kept apart from the synced settings: whether this
 * person has seen a tip is a fact about this device, not a preference to carry to another.
 */
internal class TerminalTips(private val preferences: SharedPreferences) {
    private val state = MutableStateFlow(preferences.getStringSet(KEY, emptySet()).orEmpty())
    val shown: StateFlow<Set<String>> = state.asStateFlow()

    fun markShown(tip: String) {
        val updated = state.value + tip
        preferences.edit { putStringSet(KEY, updated) }
        state.value = updated
    }

    private companion object {
        const val KEY = "shown"
    }
}
