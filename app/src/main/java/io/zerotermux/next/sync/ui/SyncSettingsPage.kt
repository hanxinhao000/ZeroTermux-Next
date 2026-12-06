package io.zerotermux.next.sync.ui

import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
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
import io.zerotermux.next.ssh.SshKey
import io.zerotermux.next.ssh.SshKeyActions
import java.net.URI
import io.zerotermux.next.R
import io.zerotermux.next.common.CenteredList
import io.zerotermux.next.common.ChoiceRow
import io.zerotermux.next.common.stringResource
import io.zerotermux.next.ssh.SshAuthMethod
import io.zerotermux.next.ssh.SshAuthentication
import io.zerotermux.next.ssh.ui.SshAuthenticationFields
import io.zerotermux.next.sync.SyncConfiguration
import io.zerotermux.next.sync.SyncMethod

@Composable
internal fun SyncSettingsPage(
    saved: SyncConfiguration?,
    keys: List<SshKey>,
    keyActions: SshKeyActions,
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
                    SshAuthenticationFields(authentication, keys, keyActions) { selection ->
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
