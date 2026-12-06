package io.zerotermux.next.ssh.ui

import androidx.compose.material3.HorizontalDivider
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.LinearProgressIndicator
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
import io.zerotermux.next.common.keepTogether
import io.zerotermux.next.ssh.SshAuthenticator
import io.zerotermux.next.ssh.SshKey
import io.zerotermux.next.ssh.SshKeyActions
import io.zerotermux.next.ssh.initialStep
import io.zerotermux.next.R
import io.zerotermux.next.common.ActionTextButton
import io.zerotermux.next.common.AppIcon
import io.zerotermux.next.common.SegmentOption
import io.zerotermux.next.common.SegmentedChoice
import io.zerotermux.next.common.facts
import io.zerotermux.next.common.stringResource
import io.zerotermux.next.ssh.AuthStep
import io.zerotermux.next.ssh.KeyRequest
import io.zerotermux.next.ssh.SshAuthMethod
import io.zerotermux.next.ssh.SshAuthentication
import io.zerotermux.next.ssh.SshHost
import kotlinx.coroutines.withTimeoutOrNull

@Composable
internal fun SshAuthenticationFields(
    selection: SshAuthentication,
    keys: List<SshKey>,
    keyActions: SshKeyActions,
    onSelection: (SshAuthentication) -> Unit,
) {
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

    SshKeyCreation(request, keyActions) { key ->
        request = null
        if (key != null) onSelection(selection.copy(keyId = key.id))
    }
}

/**
 * The steps of signing in with a key: a passphrase for a protected key, or for a security key
 * waiting for it to be connected, its PIN if it has one, and a touch. Waiting steps move on by
 * themselves when the key responds and time out if it never does.
 */
@Composable
internal fun SshAuthenticationDialog(
    host: SshHost,
    /** The key the host signs in with, if any. */
    key: SshKey?,
    step: AuthStep,
    authenticator: SshAuthenticator,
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
        AuthStep.Canceled -> R.string.ssh_auth_canceled
        AuthStep.TimedOut -> R.string.ssh_auth_timed_out
    }
    val keyName = key?.name.orEmpty()
    val body = when (step) {
        AuthStep.Passphrase -> stringResource(R.string.ssh_passphrase_body, keepTogether(keyName))
        AuthStep.ConnectKey -> stringResource(R.string.ssh_fido_connect_body, keepTogether(keyName))
        AuthStep.Pin -> stringResource(R.string.ssh_fido_pin_body)
        AuthStep.Touch -> stringResource(R.string.ssh_fido_touch_body)
        AuthStep.Canceled, AuthStep.TimedOut -> stringResource(R.string.ssh_auth_ended_body)
    }
    var secret by remember(step) { mutableStateOf("") }

    LaunchedEffect(host.id, step) {
        when (step) {
            AuthStep.ConnectKey -> if (withTimeoutOrNull(SECURITY_KEY_TIMEOUT_MS) { authenticator.keyConnected() } == null) {
                onStep(AuthStep.TimedOut)
            } else {
                onStep(if (key?.pin == true) AuthStep.Pin else AuthStep.Touch)
            }
            AuthStep.Touch -> if (withTimeoutOrNull(SECURITY_KEY_TIMEOUT_MS) { authenticator.keyTouched() } == null) {
                onStep(AuthStep.TimedOut)
            } else {
                onComplete()
            }
            else -> Unit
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
                Text(host.endpoint(), color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(body)
                if (step == AuthStep.Passphrase || step == AuthStep.Pin) {
                    OutlinedTextField(
                        value = secret,
                        onValueChange = { secret = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = {
                            Text(stringResource(if (step == AuthStep.Pin) R.string.ssh_pin_label else R.string.ssh_passphrase_label))
                        },
                        keyboardOptions = KeyboardOptions(
                            keyboardType = if (step == AuthStep.Pin) KeyboardType.NumberPassword else KeyboardType.Password,
                        ),
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                    )
                }
                if (step == AuthStep.ConnectKey || step == AuthStep.Touch) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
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
            when (step) {
                AuthStep.Passphrase -> ActionTextButton(enabled = secret.isNotEmpty(), onClick = onComplete) {
                    Text(stringResource(R.string.ssh_unlock))
                }
                AuthStep.Pin -> ActionTextButton(enabled = secret.length >= 4, onClick = { onStep(AuthStep.Touch) }) {
                    Text(stringResource(R.string.ssh_continue))
                }
                AuthStep.Canceled, AuthStep.TimedOut -> ActionTextButton(
                    onClick = { host.authentication.initialStep(key)?.let(onStep) },
                ) { Text(stringResource(R.string.retry)) }
                AuthStep.ConnectKey, AuthStep.Touch -> Unit
            }
        },
    )
}

/** How long a waiting step gives the person to connect or touch the key. */
private const val SECURITY_KEY_TIMEOUT_MS = 30_000L

