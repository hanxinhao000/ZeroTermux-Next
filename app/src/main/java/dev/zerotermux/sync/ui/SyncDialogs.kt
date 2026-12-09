package dev.zerotermux.sync.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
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
import dev.zerotermux.common.facts
import dev.zerotermux.common.keepTogether
import dev.zerotermux.common.pluralStringResource
import dev.zerotermux.common.stringResource
import dev.zerotermux.sync.SyncConflict
import dev.zerotermux.sync.SyncConflictChoice
import dev.zerotermux.sync.SyncConflictRequest
import dev.zerotermux.sync.SyncPassphrasePurpose
import dev.zerotermux.sync.SyncPassphraseRequest
import dev.zerotermux.sync.SyncPlan
import dev.zerotermux.sync.SyncSection

/**
 * The merge confirmation: lists what this device receives and what the remote receives,
 * plus the key counts, before anything is written. Shown only when the plan touches something.
 */
@Composable
internal fun SyncConfirmDialog(plan: SyncPlan, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val incomingLabels = ArrayList<String>()
    val outgoingLabels = ArrayList<String>()
    for (section in plan.incoming) {
        if (section != SyncSection.Keys) incomingLabels += sectionLabel(section)
    }
    for (section in plan.outgoing) {
        if (section != SyncSection.Keys) outgoingLabels += sectionLabel(section)
    }
    val incoming = incomingLabels.joinToString(stringResource(R.string.sync_list_separator))
    val outgoing = outgoingLabels.joinToString(stringResource(R.string.sync_list_separator))
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(
                    if (plan.restore) R.string.sync_confirm_restore_title else R.string.sync_confirm_title,
                ),
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (incoming.isNotEmpty()) {
                    Text(stringResource(R.string.sync_confirm_incoming, incoming))
                }
                if (outgoing.isNotEmpty()) {
                    Text(stringResource(R.string.sync_confirm_outgoing, outgoing))
                }
                plan.keysOutgoing?.let { count ->
                    if (count > 0) {
                        Text(pluralStringResource(R.plurals.sync_keys_upload, count, count))
                    } else {
                        Text(stringResource(R.string.sync_confirm_keys_clear))
                    }
                }
                plan.keysIncoming?.let { count ->
                    if (count > 0) {
                        Text(pluralStringResource(R.plurals.sync_keys_import, count, count))
                    } else {
                        Text(stringResource(R.string.sync_confirm_keys_clear_local))
                    }
                }
            }
        },
        dismissButton = {
            ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
        confirmButton = {
            ActionTextButton(onClick = onConfirm) {
                Text(
                    stringResource(
                        if (plan.restore) {
                            R.string.sync_confirm_restore_action
                        } else {
                            R.string.sync_confirm_action
                        },
                    ),
                )
            }
        },
    )
}

/**
 * The conflict resolver: every item both sides changed differently gets a per-item choice of
 * this device or the remote; nothing is written until every conflict has an answer.
 */
@Composable
internal fun SyncConflictDialog(
    request: SyncConflictRequest,
    onResolve: (Map<String, SyncConflictChoice>) -> Unit,
    onDismiss: () -> Unit,
) {
    val choices = remember { mutableStateMapOf<String, SyncConflictChoice>() }
    val complete = request.conflicts.all { it.key in choices }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.sync_conflicts_title)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                request.conflicts.forEach { conflict ->
                    ConflictRow(
                        conflict = conflict,
                        selected = choices[conflict.key],
                        onSelect = { choices[conflict.key] = it },
                    )
                }
            }
        },
        dismissButton = {
            ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
        confirmButton = {
            ActionTextButton(
                enabled = complete,
                onClick = { onResolve(choices.toMap()) },
            ) {
                Text(stringResource(R.string.sync_conflicts_apply))
            }
        },
    )
}

@Composable
private fun ConflictRow(
    conflict: SyncConflict,
    selected: SyncConflictChoice?,
    onSelect: (SyncConflictChoice) -> Unit,
) {
    val deleted = when {
        conflict.localDeleted -> stringResource(R.string.sync_conflict_deleted_local)
        conflict.remoteDeleted -> stringResource(R.string.sync_conflict_deleted_remote)
        else -> null
    }
    Column(Modifier.selectableGroup()) {
        Text(
            facts(
                stringResource(conflict.kindLabel),
                conflict.name?.let(::keepTogether),
                deleted,
            ),
            style = MaterialTheme.typography.bodyMedium,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ActionTextButton(
                onClick = { onSelect(SyncConflictChoice.Local) },
                contentColor = if (selected == SyncConflictChoice.Local) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            ) {
                Text(stringResource(R.string.sync_conflict_keep_local))
            }
            ActionTextButton(
                onClick = { onSelect(SyncConflictChoice.Remote) },
                contentColor = if (selected == SyncConflictChoice.Remote) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            ) {
                Text(stringResource(R.string.sync_conflict_keep_remote))
            }
        }
    }
}

@Composable
internal fun sectionLabel(section: SyncSection): String = stringResource(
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
