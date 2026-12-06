package io.zerotermux.next.ssh.ui

import androidx.compose.material3.HorizontalDivider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import io.zerotermux.next.R
import io.zerotermux.next.common.ActionTextButton
import io.zerotermux.next.common.AppIcon
import io.zerotermux.next.common.SegmentOption
import io.zerotermux.next.common.SegmentedChoice
import io.zerotermux.next.common.facts
import io.zerotermux.next.common.stringResource
import io.zerotermux.next.ssh.data.SshHost

internal enum class SshAuthMethod(val label: Int, val shortLabel: Int) {
    Password(R.string.ssh_auth_password, R.string.ssh_auth_password),
    Key(R.string.ssh_auth_key, R.string.ssh_auth_key),
    SecurityKey(R.string.ssh_auth_fido, R.string.ssh_auth_security_key),
}

internal data class SshAuthentication(
    val method: SshAuthMethod = SshAuthMethod.Password,
    /** The [SshKey] used for key and security-key sign-in. */
    val keyId: String? = null,
) {
    val isReady: Boolean get() = method == SshAuthMethod.Password || keyId != null
}

internal fun readSshAuthentication(methodName: String?, keyId: String?): SshAuthentication =
    SshAuthentication(
        method = SshAuthMethod.entries.firstOrNull { it.name == methodName } ?: SshAuthMethod.Password,
        keyId = keyId?.takeIf { it.isNotEmpty() },
    )

internal enum class AuthStep { Passphrase, ConnectKey, Pin, Touch, Canceled, TimedOut }

internal fun SshAuthentication.initialStep(keys: SshKeyStore): AuthStep? = when {
    method == SshAuthMethod.SecurityKey -> AuthStep.ConnectKey
    method == SshAuthMethod.Key && keys.find(keyId)?.passphrase == true -> AuthStep.Passphrase
    else -> null
}

@Composable
internal fun SshAuthenticationFields(selection: SshAuthentication, onSelection: (SshAuthentication) -> Unit) {
    val store = LocalSshKeys.current
    val keys by store.keys.collectAsStateWithLifecycle()
    var showKeys by rememberSaveable { mutableStateOf(false) }
    var request by rememberSaveable { mutableStateOf<KeyRequest?>(null) }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.ssh_authentication), style = MaterialTheme.typography.labelLarge)
        SegmentedChoice(
            options = SshAuthMethod.entries.map {
                SegmentOption(
                    stringResource(it.shortLabel),
                    compactLabel = when (it) {
                        SshAuthMethod.SecurityKey -> "FIDO2"
                        SshAuthMethod.Key -> stringResource(R.string.ssh_auth_key_compact)
                        SshAuthMethod.Password -> null
                    },
                )
            },
            selected = selection.method.ordinal,
            onSelect = { index ->
                val method = SshAuthMethod.entries[index]
                if (method != selection.method) onSelection(SshAuthentication(method))
            },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
        )
        if (selection.method == SshAuthMethod.Password) {
            Text(
                stringResource(R.string.ssh_password_preview),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            val securityKey = selection.method == SshAuthMethod.SecurityKey
            val choices = keys.filter { it.type.securityKey == securityKey }
            val creations = if (securityKey) listOf(KeyRequest.SecurityKey) else listOf(KeyRequest.Generate, KeyRequest.Import)
            val chosen = keys.find { it.id == selection.keyId }
            Box {
                // Text starts at the same left edge as the fields above it.
                ActionTextButton(
                    onClick = { showKeys = true },
                    contentPadding = PaddingValues(start = 0.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                ) {
                    Text(chosen?.name ?: stringResource(R.string.ssh_choose_key))
                    AppIcon(R.drawable.ic_expand_more, modifier = Modifier.padding(start = 4.dp))
                }
                DropdownMenu(expanded = showKeys, onDismissRequest = { showKeys = false }) {
                    choices.forEach { key ->
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(key.name)
                                    Text(
                                        key.summary(),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            },
                            leadingIcon = { SshKeyIcon(key, size = 32.dp) },
                            onClick = {
                                showKeys = false
                                onSelection(selection.copy(keyId = key.id))
                            },
                        )
                    }
                    if (choices.isNotEmpty()) HorizontalDivider()
                    creations.forEach { creation ->
                        DropdownMenuItem(
                            text = { Text(stringResource(creation.label)) },
                            leadingIcon = { AppIcon(creation.icon) },
                            onClick = {
                                showKeys = false
                                request = creation
                            },
                        )
                    }
                }
            }
        }
    }

    SshKeyCreation(request) { key ->
        request = null
        if (key != null) onSelection(selection.copy(keyId = key.id))
    }
}

@Composable
internal fun SimulatedAuthenticationDialog(
    host: SshHost,
    step: AuthStep,
    onStep: (AuthStep) -> Unit,
    onComplete: () -> Unit,
    onChangeMethod: () -> Unit,
    onClose: () -> Unit,
) {
    val finished = step == AuthStep.Canceled || step == AuthStep.TimedOut
    val title = when (step) {
        AuthStep.Passphrase -> R.string.ssh_passphrase_prompt
        AuthStep.ConnectKey -> R.string.ssh_fido_connect
        AuthStep.Pin -> R.string.ssh_fido_pin
        AuthStep.Touch -> R.string.ssh_fido_touch
        AuthStep.Canceled -> R.string.ssh_simulation_canceled
        AuthStep.TimedOut -> R.string.ssh_simulation_timed_out
    }
    val body = when (step) {
        AuthStep.Passphrase -> R.string.ssh_passphrase_body
        AuthStep.ConnectKey -> R.string.ssh_fido_connect_body
        AuthStep.Pin -> R.string.ssh_fido_pin_body
        AuthStep.Touch -> R.string.ssh_fido_touch_body
        AuthStep.Canceled, AuthStep.TimedOut -> R.string.ssh_simulation_ended_body
    }
    val action = when (step) {
        AuthStep.Passphrase -> R.string.ssh_mock_passphrase
        AuthStep.ConnectKey -> R.string.ssh_mock_attached
        AuthStep.Pin -> R.string.ssh_mock_verify
        AuthStep.Touch -> R.string.ssh_mock_touch
        AuthStep.Canceled, AuthStep.TimedOut -> R.string.retry
    }
    var pin by remember(step) { mutableStateOf("") }
    val keys = LocalSshKeys.current

    LaunchedEffect(host.id, step) {
        if (step == AuthStep.ConnectKey || step == AuthStep.Touch) {
            delay(18_000)
            onStep(AuthStep.TimedOut)
        }
    }

    fun dismiss() {
        if (finished) onClose() else onStep(AuthStep.Canceled)
    }

    AlertDialog(
        onDismissRequest = ::dismiss,
        title = { Text(stringResource(title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(facts(stringResource(R.string.ssh_simulated), host.name))
                Text(stringResource(body))
                if (step == AuthStep.Pin) {
                    OutlinedTextField(
                        value = pin,
                        onValueChange = { if ("0000".startsWith(it)) pin = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.ssh_mock_pin_hint)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                    )
                }
                if (finished) {
                    ActionTextButton(onClick = onChangeMethod) { Text(stringResource(R.string.ssh_change_method)) }
                }
            }
        },
        dismissButton = {
            ActionTextButton(onClick = ::dismiss) { Text(stringResource(if (finished) R.string.close else R.string.cancel)) }
        },
        confirmButton = {
            ActionTextButton(
                enabled = step != AuthStep.Pin || pin == "0000",
                onClick = {
                    when (step) {
                        AuthStep.Passphrase, AuthStep.Touch -> onComplete()
                        AuthStep.ConnectKey -> onStep(
                            if (keys.find(host.authentication.keyId)?.pin == true) AuthStep.Pin else AuthStep.Touch,
                        )
                        AuthStep.Pin -> onStep(AuthStep.Touch)
                        AuthStep.Canceled, AuthStep.TimedOut -> host.authentication.initialStep(keys)?.let(onStep)
                    }
                },
            ) { Text(stringResource(action)) }
        },
    )
}
