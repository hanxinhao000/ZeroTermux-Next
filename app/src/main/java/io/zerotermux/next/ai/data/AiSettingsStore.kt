package io.zerotermux.next.ai.data

import android.content.SharedPreferences
import androidx.core.content.edit
import io.zerotermux.next.ai.AiApproval
import io.zerotermux.next.ai.AiConnection
import io.zerotermux.next.ai.AiFormat
import io.zerotermux.next.ai.AiSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class AiSettingsStore(private val preferences: SharedPreferences) {
    private val state = MutableStateFlow(read())
    val settings: StateFlow<AiSettings> = state.asStateFlow()

    fun setEnabled(enabled: Boolean) {
        preferences.edit { putBoolean("enabled", enabled) }
        state.value = state.value.copy(enabled = enabled)
    }

    fun setSendContext(send: Boolean) {
        preferences.edit { putBoolean("send_context", send) }
        state.value = state.value.copy(sendContext = send)
    }

    fun setSendOutput(send: Boolean) {
        preferences.edit { putBoolean("send_output", send) }
        state.value = state.value.copy(sendOutput = send)
    }

    fun setApproval(approval: AiApproval) {
        preferences.edit { putString("approval", approval.name) }
        state.value = state.value.copy(approval = approval)
    }

    fun removeConnection() {
        preferences.edit {
            remove("format")
            remove("address")
            remove("model")
            remove("api_key_set")
        }
        state.value = state.value.copy(connection = null)
    }

    fun saveConnection(connection: AiConnection) {
        preferences.edit {
            putString("format", connection.format.name)
            putString("address", connection.address)
            putString("model", connection.model)
            putBoolean("api_key_set", connection.apiKeySet)
        }
        state.value = state.value.copy(connection = connection)
    }

    private fun read(): AiSettings {
        val format = AiFormat.entries.firstOrNull { it.name == preferences.getString("format", null) }
        val address = preferences.getString("address", null)
        val connection = if (format != null && address != null) {
            AiConnection(
                format = format,
                address = address,
                model = preferences.getString("model", "").orEmpty(),
                apiKeySet = preferences.getBoolean("api_key_set", false),
            )
        } else {
            null
        }
        return AiSettings(
            enabled = preferences.getBoolean("enabled", false),
            connection = connection,
            sendContext = preferences.getBoolean("send_context", true),
            sendOutput = preferences.getBoolean("send_output", false),
            approval = AiApproval.entries.firstOrNull { it.name == preferences.getString("approval", null) }
                ?: AiApproval.ReadOnly,
        )
    }
}
