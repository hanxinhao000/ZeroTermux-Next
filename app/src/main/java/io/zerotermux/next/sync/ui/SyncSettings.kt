package io.zerotermux.next.sync.ui

import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import java.net.URI
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import io.zerotermux.next.R
import io.zerotermux.next.common.CenteredList
import io.zerotermux.next.common.ChoiceRow
import io.zerotermux.next.common.stringResource
import io.zerotermux.next.ssh.ui.SshAuthMethod
import io.zerotermux.next.ssh.ui.SshAuthentication
import io.zerotermux.next.ssh.ui.SshAuthenticationFields
import io.zerotermux.next.ssh.ui.readSshAuthentication

internal enum class SyncMethod(val label: Int) {
    WebDav(R.string.sync_webdav),
    Workers(R.string.sync_workers),
    Sftp(R.string.sync_sftp),
}

internal data class SyncConfiguration(
    val method: SyncMethod,
    val address: String,
    val username: String = "",
    val directory: String = "",
    val port: Int = 22,
    val authentication: SshAuthentication = SshAuthentication(),
    /** Workers needs an API token. The prototype records only that one was entered, never the token itself. */
    val apiTokenSet: Boolean = false,
)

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

@Composable
internal fun SyncSettingsPage(
    saved: SyncConfiguration?,
    onSave: (SyncConfiguration) -> Unit,
    modifier: Modifier = Modifier,
) {
    var method by rememberSaveable { mutableStateOf(saved?.method ?: SyncMethod.WebDav) }
    val prior = saved?.takeIf { it.method == method }
    var address by rememberSaveable(method) { mutableStateOf(prior?.address.orEmpty()) }
    var username by rememberSaveable(method) { mutableStateOf(prior?.username.orEmpty()) }
    var directory by rememberSaveable(method) { mutableStateOf(prior?.directory.orEmpty()) }
    var port by rememberSaveable(method) { mutableStateOf(prior?.port?.toString() ?: "22") }
    var authMethod by rememberSaveable(method) {
        mutableStateOf(prior?.authentication?.method ?: SshAuthMethod.Password)
    }
    var keyId by rememberSaveable(method) { mutableStateOf(prior?.authentication?.keyId) }
    var apiToken by rememberSaveable(method) { mutableStateOf("") }
    val authentication = SshAuthentication(authMethod, keyId)
    val tokenSet = apiToken.isNotBlank() || prior?.apiTokenSet == true
    val config = buildSyncConfiguration(method, address, username, directory, port, authentication, tokenSet)

    CenteredList(modifier) {
        item {
            Text(
                stringResource(R.string.sync_preview_notice),
                modifier = Modifier.padding(horizontal = 16.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Column(Modifier.selectableGroup()) {
                SyncMethod.entries.forEach { choice ->
                    ChoiceRow(choice.label, selected = method == choice, onClick = { method = choice })
                }
            }
        }
        item {
            Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val input = Modifier.fillMaxWidth()
                val addressLabel = when (method) {
                    SyncMethod.WebDav -> R.string.sync_webdav_url
                    SyncMethod.Workers -> R.string.sync_worker_url
                    SyncMethod.Sftp -> R.string.ssh_address
                }
                OutlinedTextField(
                    value = address,
                    onValueChange = { address = it },
                    modifier = input,
                    label = { Text(stringResource(addressLabel)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
                )
                if (method == SyncMethod.Workers) {
                    // Masked; once saved, the field shows dots as its placeholder and typing replaces the token.
                    OutlinedTextField(
                        value = apiToken,
                        onValueChange = { apiToken = it.trim() },
                        modifier = input,
                        label = { Text(stringResource(R.string.sync_api_token)) },
                        placeholder = if (prior?.apiTokenSet == true) { { Text("••••••••••••") } } else null,
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    )
                }
                if (method == SyncMethod.Sftp) {
                    OutlinedTextField(
                        value = port,
                        onValueChange = { port = it },
                        modifier = input,
                        label = { Text(stringResource(R.string.ssh_port)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    )
                }
                if (method != SyncMethod.Workers) {
                    OutlinedTextField(
                        value = username,
                        onValueChange = { username = it },
                        modifier = input,
                        label = {
                            Text(stringResource(
                                if (method == SyncMethod.WebDav) R.string.sync_optional_user else R.string.ssh_username,
                            ))
                        },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
                    )
                    OutlinedTextField(
                        value = directory,
                        onValueChange = { directory = it },
                        modifier = input,
                        label = { Text(stringResource(R.string.sync_optional_directory)) },
                        singleLine = true,
                    )
                }
                if (method == SyncMethod.Sftp) {
                    SshAuthenticationFields(authentication) { selection ->
                        authMethod = selection.method
                        keyId = selection.keyId
                    }
                }
                Button(
                    enabled = config != null && config != saved,
                    onClick = { if (config != null) onSave(config) },
                    elevation = null,
                ) {
                    Text(stringResource(if (config != null && config == saved) R.string.sync_config_saved
                    else R.string.save_sync_config))
                }
            }
        }
    }
}

private fun buildSyncConfiguration(
    method: SyncMethod,
    address: String,
    username: String,
    directory: String,
    port: String,
    authentication: SshAuthentication,
    apiTokenSet: Boolean,
): SyncConfiguration? {
    val host = address.trim()
    if (method == SyncMethod.Sftp) {
        val portNumber = port.trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        if (host.isEmpty() || host.any { it.isWhitespace() || it == '/' || it == '@' } ||
            username.isBlank() || username.trim().any { it.isWhitespace() || it == '@' } ||
            !authentication.isReady
        ) return null
        return SyncConfiguration(method, host, username.trim(), directory.trim(), portNumber, authentication)
    }
    val uri = runCatching { URI(host) }.getOrNull() ?: return null
    val validScheme = uri.scheme.equals("https", ignoreCase = true) ||
        (method == SyncMethod.WebDav && uri.scheme.equals("http", ignoreCase = true))
    if (!validScheme || uri.host.isNullOrEmpty() || uri.userInfo != null) return null
    return if (method == SyncMethod.Workers) {
        if (!apiTokenSet) null else SyncConfiguration(method, host, apiTokenSet = true)
    }
    else SyncConfiguration(method, host, username.trim(), directory.trim())
}
