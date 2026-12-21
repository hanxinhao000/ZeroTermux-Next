package dev.zerotermux.sync.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import kotlinx.coroutines.launch
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.AppDialog
import dev.zerotermux.common.FieldSupportingText
import dev.zerotermux.common.fieldError
import dev.zerotermux.common.Reveal
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import dev.zerotermux.common.SegmentOption
import dev.zerotermux.common.SegmentedChoice
import dev.zerotermux.common.facts
import dev.zerotermux.common.keepTogether
import dev.zerotermux.common.pluralStringResource
import dev.zerotermux.common.stringResource
import dev.zerotermux.sync.SyncConflict
import dev.zerotermux.sync.SyncFailure
import dev.zerotermux.sync.SyncConflictChoice
import dev.zerotermux.sync.SyncConflictRequest
import dev.zerotermux.sync.SyncPassphrasePurpose
import dev.zerotermux.sync.SyncPassphraseRequest
import dev.zerotermux.sync.SyncPlan
import dev.zerotermux.sync.SyncSection
import dev.zerotermux.sync.syncPassphraseLongEnough
import dev.zerotermux.sync.SYNC_PASSPHRASE_MIN_LENGTH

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
    val incoming = incomingLabels.joinToString(stringResource(R.string.list_separator))
    val outgoing = outgoingLabels.joinToString(stringResource(R.string.list_separator))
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
                if (plan.keysRemoved.isNotEmpty()) {
                    val separator = stringResource(R.string.list_separator)
                    val names = plan.keysRemoved.joinToString(separator, transform = ::keepTogether)
                    Text(
                        stringResource(R.string.sync_confirm_keys_removed, names),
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
                Text(stringResource(R.string.sync_conflicts_body), style = MaterialTheme.typography.bodyMedium)
                if (request.keysRemoved.isNotEmpty()) {
                    val separator = stringResource(R.string.list_separator)
                    val names = request.keysRemoved.joinToString(separator, transform = ::keepTogether)
                    Text(
                        stringResource(R.string.sync_confirm_keys_removed, names),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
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
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            facts(
                stringResource(conflict.kindLabel),
                conflict.name?.let(::keepTogether),
                deleted,
            ),
            style = MaterialTheme.typography.bodyMedium,
        )
        // The app's one segmented control, so the kept side reads as selected at a glance.
        SegmentedChoice(
            options = listOf(
                SegmentOption(stringResource(R.string.sync_conflict_keep_local)),
                SegmentOption(stringResource(R.string.sync_conflict_keep_remote)),
            ),
            selected = when (selected) {
                SyncConflictChoice.Local -> 0
                SyncConflictChoice.Remote -> 1
                null -> -1
            },
            onSelect = { index ->
                onSelect(if (index == 0) SyncConflictChoice.Local else SyncConflictChoice.Remote)
            },
        )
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
    AppDialog(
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
 * Setting or changing the shared sync passphrase from the settings page. Every device uses the
 * same passphrase, so it is checked against the keys already on the remote before it takes
 * effect, and changing it asks for the current one to re-seal those keys. The dialog stays open
 * while that runs and says what went wrong in place.
 */
@Composable
internal fun SyncPassphraseSetupDialog(
    changing: Boolean,
    /** Takes the current passphrase (null when setting one) and the new one; null means it worked. */
    onSubmit: suspend (current: String?, passphrase: String) -> SyncFailure?,
    onDismiss: () -> Unit,
) {
    // The passphrases must not end up in saved instance state, so they use remember rather than rememberSaveable.
    var current by remember { mutableStateOf("") }
    var passphrase by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<SyncFailure?>(null) }
    val scope = rememberCoroutineScope()
    val mismatch = confirm.isNotEmpty() && passphrase != confirm
    val longEnough = syncPassphraseLongEnough(passphrase)
    val ready = longEnough && passphrase == confirm && (!changing || current.isNotEmpty())
    AppDialog(
        onDismissRequest = { if (!working) onDismiss() },
        title = {
            Text(stringResource(if (changing) R.string.sync_passphrase_change_title else R.string.sync_passphrase_title))
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(if (changing) R.string.sync_passphrase_change_hint else R.string.sync_passphrase_hint))
                if (changing) {
                    PassphraseField(current, R.string.sync_passphrase_current_label, enabled = !working) {
                        current = it
                        failure = null
                    }
                }
                PassphraseField(
                    passphrase,
                    if (changing) R.string.sync_passphrase_new_label else R.string.sync_passphrase_label,
                    enabled = !working,
                    // Shown from the start so the rule is known before typing; it turns into
                    // an error only once something too short has been typed.
                    supporting = pluralStringResource(
                        R.plurals.sync_passphrase_min_length, SYNC_PASSPHRASE_MIN_LENGTH, SYNC_PASSPHRASE_MIN_LENGTH,
                    ),
                    tooShort = passphrase.isNotEmpty() && !longEnough,
                ) {
                    passphrase = it
                    failure = null
                }
                PassphraseField(
                    confirm,
                    R.string.sync_passphrase_confirm_label,
                    enabled = !working,
                    error = if (mismatch) stringResource(R.string.sync_passphrase_mismatch) else null,
                ) { confirm = it }
                Reveal(visible = working || failure != null) {
                    Text(
                        when (val shown = failure) {
                            null -> stringResource(R.string.sync_passphrase_checking)
                            SyncFailure.Passphrase -> stringResource(
                                if (changing) R.string.sync_passphrase_current_wrong else R.string.sync_passphrase_differs,
                            )
                            else -> stringResource(shown.label)
                        },
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (failure != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        dismissButton = {
            ActionTextButton(enabled = !working, onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
        confirmButton = {
            ActionTextButton(
                enabled = ready && !working,
                onClick = {
                    working = true
                    failure = null
                    scope.launch {
                        val result = onSubmit(current.takeIf { changing }, passphrase)
                        working = false
                        if (result == null) onDismiss() else failure = result
                    }
                },
            ) {
                Text(stringResource(R.string.save))
            }
        },
    )
}

@Composable
private fun PassphraseField(
    value: String,
    label: Int,
    enabled: Boolean,
    error: String? = null,
    /** A standing requirement under the field; [tooShort] marks it as unmet. */
    supporting: String? = null,
    tooShort: Boolean = false,
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        modifier = Modifier.fieldError(error ?: supporting.takeIf { tooShort }).fillMaxWidth(),
        label = { Text(stringResource(label)) },
        enabled = enabled,
        isError = error != null || tooShort,
        supportingText = { FieldSupportingText(error ?: supporting) },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
    )
}
