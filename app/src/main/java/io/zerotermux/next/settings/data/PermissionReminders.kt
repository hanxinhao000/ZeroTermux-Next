package io.zerotermux.next.settings.data

import android.content.SharedPreferences
import androidx.core.content.edit
import io.zerotermux.next.settings.AppPermission
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Home reminder choices: permissions the person chose not to be reminded about again. */
internal class PermissionReminders(private val preferences: SharedPreferences) {
    private val state = MutableStateFlow(preferences.getStringSet(KEY, emptySet()).orEmpty())
    val dismissed: StateFlow<Set<String>> = state.asStateFlow()

    fun dismiss(permissions: Collection<AppPermission>) {
        val updated = state.value + permissions.map { it.name }
        preferences.edit { putStringSet(KEY, updated) }
        state.value = updated
    }

    private companion object {
        const val KEY = "dismissed"
    }
}
