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

internal class AiSettingsStore(
    private val preferences: SharedPreferences,
    private val keys: AiKeyStore,
) {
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
        keys.clear()
        state.value = state.value.copy(connection = null)
    }

    /**
     * Saves the connection; [apiKey] replaces the stored key when given, and an empty field keeps
     * the stored one. [AiConnection.apiKeySet] is re-derived from the key store, not trusted.
     */
    fun saveConnection(connection: AiConnection, apiKey: String?) {
        if (!apiKey.isNullOrBlank()) keys.save(apiKey)
        preferences.edit {
            putString("format", connection.format.name)
            putString("address", connection.address)
            putString("model", connection.model)
            remove("api_key_set")
        }
        state.value = state.value.copy(connection = connection.copy(apiKeySet = keys.hasKey()))
    }

    private fun read(): AiSettings {
        val format = AiFormat.entries.firstOrNull { it.name == preferences.getString("format", null) }
        val address = preferences.getString("address", null)
        val connection = if (format != null && address != null) {
            AiConnection(
                format = format,
                address = address,
                model = preferences.getString("model", "").orEmpty(),
                apiKeySet = keys.hasKey(),
            )
        } else {
            null
        }
        return AiSettings(
            enabled = preferences.getBoolean("enabled", false),
            connection = connection,
            sendContext = preferences.getBoolean("send_context", true),
            approval = AiApproval.entries.firstOrNull { it.name == preferences.getString("approval", null) }
                ?: AiApproval.ReadOnly,
        )
    }
}
