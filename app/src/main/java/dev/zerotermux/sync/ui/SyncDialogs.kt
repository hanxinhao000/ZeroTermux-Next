package dev.zerotermux.sync.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.pluralStringResource
import dev.zerotermux.common.stringResource
import dev.zerotermux.sync.SyncDirection
import dev.zerotermux.sync.SyncPassphrasePurpose
import dev.zerotermux.sync.SyncPassphraseRequest
import dev.zerotermux.sync.SyncPlan
import dev.zerotermux.sync.SyncSection

/**
 * The overwrite confirmation: names the direction, lists the categories that differ and warns
 * when a restore would discard newer local changes. Shown only when the plan touches something.
 */
@Composable
internal fun SyncConfirmDialog(plan: SyncPlan, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val upload = plan.direction == SyncDirection.Upload
    val names = ArrayList<String>(plan.sections.size)
    for (section in plan.sections) {
        if (section != SyncSection.Keys) names += sectionLabel(section)
    }
    val sections = names.joinToString(stringResource(R.string.sync_list_separator))
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (upload) R.string.sync_confirm_upload_title else R.string.sync_confirm_restore_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (sections.isNotEmpty()) {
                    Text(stringResource(R.string.sync_confirm_overwrite, sections))
                }
                if (plan.direction == SyncDirection.Upload && plan.keysCount > 0) {
                    Text(pluralStringResource(R.plurals.sync_keys_upload, plan.keysCount, plan.keysCount))
                } else if (plan.direction == SyncDirection.Upload && SyncSection.Keys in plan.sections) {
                    Text(stringResource(R.string.sync_confirm_keys_clear))
                } else if (plan.direction == SyncDirection.Restore && plan.remoteHasKeys) {
                    Text(stringResource(R.string.sync_confirm_keys_restore))
                }
                if (plan.localNewer) {
                    Text(
                        stringResource(R.string.sync_confirm_local_newer),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        dismissButton = {
            ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
        confirmButton = {
            ActionTextButton(onClick = onConfirm) {
                Text(stringResource(if (upload) R.string.sync_confirm_upload_action else R.string.sync_confirm_restore_action))
            }
        },
    )
}

@Composable
private fun sectionLabel(section: SyncSection): String = stringResource(
    when (section) {
        SyncSection.Hosts -> R.string.sync_section_hosts
        SyncSection.Profiles -> R.string.sync_section_profiles
        SyncSection.Plugins -> R.string.sync_section_plugins
        SyncSection.Settings -> R.string.sync_section_settings
        SyncSection.Keys -> R.string.sync_section_keys
    },
)

/**
 * The engine's passphrase prompt while a run encrypts or decrypts the keys file. The answer goes
 * straight back to the run; the passphrase is never stored.
 */
@Composable
internal fun SyncPassphraseDialog(request: SyncPassphraseRequest, onAnswer: (String) -> Unit, onCancel: () -> Unit) {
    // The passphrase must not end up in saved instance state, so it uses remember rather than rememberSaveable.
    var passphrase by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.sync_passphrase_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(
                        if (request.purpose == SyncPassphrasePurpose.EncryptKeys) {
                            R.string.sync_passphrase_encrypt_body
                        } else {
                            R.string.sync_passphrase_decrypt_body
                        },
                    ),
                )
                OutlinedTextField(
                    value = passphrase,
                    onValueChange = { passphrase = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.sync_passphrase_label)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                )
            }
        },
        dismissButton = {
            ActionTextButton(onClick = onCancel) { Text(stringResource(R.string.cancel)) }
        },
        confirmButton = {
            ActionTextButton(enabled = passphrase.isNotEmpty(), onClick = { onAnswer(passphrase) }) {
                Text(stringResource(R.string.sync_passphrase_submit))
            }
        },
    )
}

/**
 * Setting or changing the sync passphrase from the settings page: entered twice and checked for
 * a match here; the service then verifies it round-trips through the cipher before enabling
 * key sync.
 */
@Composable
internal fun SyncPassphraseSetupDialog(onSave: (String) -> Unit, onDismiss: () -> Unit) {
    // The passphrases must not end up in saved instance state, so they use remember rather than rememberSaveable.
    var passphrase by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    val mismatch = confirm.isNotEmpty() && passphrase != confirm
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.sync_passphrase_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.sync_passphrase_hint))
                OutlinedTextField(
                    value = passphrase,
                    onValueChange = { passphrase = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.sync_passphrase_label)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                )
                OutlinedTextField(
                    value = confirm,
                    onValueChange = { confirm = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.sync_passphrase_confirm_label)) },
                    isError = mismatch,
                    supportingText = if (mismatch) {
                        { Text(stringResource(R.string.sync_passphrase_mismatch)) }
                    } else null,
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                )
            }
        },
        dismissButton = {
            ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
        confirmButton = {
            ActionTextButton(
                enabled = passphrase.isNotEmpty() && passphrase == confirm,
                onClick = { onSave(passphrase) },
            ) {
                Text(stringResource(R.string.save))
            }
        },
    )
}
