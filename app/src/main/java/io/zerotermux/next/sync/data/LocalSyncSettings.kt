package io.zerotermux.next.sync.data

import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import io.zerotermux.next.ssh.readSshAuthentication
import io.zerotermux.next.sync.SyncConfiguration
import io.zerotermux.next.sync.SyncMethod

internal class LocalSyncSettings(private val preferences: SharedPreferences) {
    private val state = MutableStateFlow(readConfiguration())
    val configuration = state.asStateFlow()

    fun save(config: SyncConfiguration) {
        preferences.edit {
            putString("method", config.method.name)
            putString("address", config.address)
            putString("username", config.username)
            putString("directory", config.directory)
            putInt("port", config.port)
            putString("authentication", config.authentication.method.name)
            putString("keyId", config.authentication.keyId)
            putBoolean("api_token_set", config.apiTokenSet)
        }
        state.value = config
    }

    private fun readConfiguration(): SyncConfiguration? {
        val method = SyncMethod.entries.firstOrNull { it.name == preferences.getString("method", null) }
            ?: return null
        val address = preferences.getString("address", null) ?: return null
        return SyncConfiguration(
            method = method,
            address = address,
            username = preferences.getString("username", "").orEmpty(),
            directory = preferences.getString("directory", "").orEmpty(),
            port = preferences.getInt("port", 22),
            authentication = readSshAuthentication(
                preferences.getString("authentication", null),
                preferences.getString("keyId", null),
            ),
            apiTokenSet = preferences.getBoolean("api_token_set", false),
        )
    }
}
