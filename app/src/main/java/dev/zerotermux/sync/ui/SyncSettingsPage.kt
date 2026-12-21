package dev.zerotermux.sync.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.FormActions
import dev.zerotermux.common.AppActionRow
import dev.zerotermux.common.CenteredList
import dev.zerotermux.common.ChoiceRow
import dev.zerotermux.common.EmptyState
import dev.zerotermux.common.FieldSupportingText
import dev.zerotermux.common.Reveal
import dev.zerotermux.common.RowGroup
import dev.zerotermux.common.StateSwap
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import dev.zerotermux.common.facts
import dev.zerotermux.common.inPlaceFade
import dev.zerotermux.common.keepTogether
import dev.zerotermux.common.plainText
import dev.zerotermux.common.relativeTime
import dev.zerotermux.common.rememberNow
import dev.zerotermux.common.stringResource
import dev.zerotermux.ssh.SshAuthMethod
import dev.zerotermux.ssh.SshAuthentication
import dev.zerotermux.ssh.SshKey
import dev.zerotermux.ssh.SshKeyActions
import dev.zerotermux.ssh.ui.SshAuthenticationDialog
import dev.zerotermux.ssh.ui.SshAuthenticationFields
import dev.zerotermux.sync.SyncAuthRequest
import dev.zerotermux.sync.SyncConfiguration
import dev.zerotermux.sync.SyncConflictChoice
import dev.zerotermux.sync.SyncConflictRequest
import dev.zerotermux.sync.SyncFailure
import dev.zerotermux.sync.SyncMethod
import dev.zerotermux.sync.SyncOutcome
import dev.zerotermux.sync.SyncPassphraseRequest
import dev.zerotermux.sync.SyncPlan
import dev.zerotermux.sync.SyncSection
import dev.zerotermux.sync.SyncSnapshot
import dev.zerotermux.sync.SyncSnapshotOrigin
import dev.zerotermux.sync.SyncStatus
import java.net.URI
import java.net.URISyntaxException
import androidx.compose.foundation.layout.PaddingValues
import dev.zerotermux.common.SwitchRow
import dev.zerotermux.common.fieldError

/**
 * The sync settings page: the destination's connection fields on top, then the actions — sync
 * now, restore from remote, the sync passphrase that guards the private keys — and the last
 * run's outcome. Everything the page shows arrives as parameters; the dialogs answer through
 * callbacks into [dev.zerotermux.sync.data.SyncService].
 */
@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun SyncSettingsPage(
    saved: SyncConfiguration?,
    keys: List<SshKey>,
    keyActions: SshKeyActions,
    status: SyncStatus,
    /** Opens a problem report for a failure that is not the person's to fix; null hides the entry. */
    onReportFailure: ((SyncFailure) -> Unit)?,
    plan: SyncPlan?,
    conflicts: SyncConflictRequest?,
    snapshots: List<SyncSnapshot>,
    passphraseRequest: SyncPassphraseRequest?,
    authRequest: SyncAuthRequest?,
    workersTokenSet: Boolean,
    workersTokenUnreadable: Boolean,
    webdavPasswordSet: Boolean,
    webdavPasswordUnreadable: Boolean,
    keySyncEnabled: Boolean,
    autoSyncEnabled: Boolean,
    onSave: (SyncConfiguration) -> Unit,
    onSaveWorkersToken: (String) -> Unit,
    onClearWorkersToken: () -> Unit,
    onSaveWebdavPassword: (String) -> Unit,
    onClearWebdavPassword: () -> Unit,
    onDeployToCloudflare: () -> Unit,
    onSyncNow: () -> Unit,
    onRestoreRemote: () -> Unit,
    onConfirmPlan: () -> Unit,
    onDismissPlan: () -> Unit,
    onResolveConflicts: (Map<String, SyncConflictChoice>) -> Unit,
    onDismissConflicts: () -> Unit,
    onRestoreSnapshot: (String) -> Unit,
    onPassphrase: (String) -> Unit,
    onCancelPassphrase: () -> Unit,
    /** Sets (current null) or changes the shared passphrase; null means it worked. */
    onSubmitPassphrase: suspend (current: String?, passphrase: String) -> SyncFailure?,
    onRemoveSyncPassphrase: () -> Unit,
    onAutoSyncChanged: (Boolean) -> Unit,
    onAuthComplete: () -> Unit,
    onAuthClose: () -> Unit,
    /** List items the app layer adds after the last group; `sync` cannot depend on what they show. */
    extraItems: LazyListScope.() -> Unit = {},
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
    // Secrets must not end up in saved instance state, so they use remember rather than rememberSaveable.
    var apiToken by remember(method) { mutableStateOf("") }
    var webdavPassword by remember(method) { mutableStateOf("") }
    // Which passphrase dialog is open: setting a first one or changing the current one.
    var setupPassphrase by rememberSaveable { mutableStateOf(false) }
    var changePassphrase by rememberSaveable { mutableStateOf(false) }
    var pendingSnapshot by remember { mutableStateOf<SyncSnapshot?>(null) }
    val authentication = SshAuthentication(authMethod, keyId)
    val tokenSet = apiToken.isNotBlank() || workersTokenSet
    val config = buildSyncConfiguration(method, address, username, directory, port, authentication, tokenSet)
    // Secrets are not part of the configuration, so a newly typed one alone is a change to save.
    val secretTyped = (method == SyncMethod.Workers && apiToken.isNotBlank()) ||
        (method == SyncMethod.WebDav && webdavPassword.isNotEmpty())
    // The form never holds the trusted host key; saving keeps it for the same endpoint, so the
    // comparison leaves it out or a trusted SFTP destination would never read as saved.
    val savedFields = saved?.copy(hostKey = null)

    CenteredList(modifier) {
        item(key = "method") {
            RowGroup(stringResource(R.string.sync_group_method), modifier = Modifier.selectableGroup()) {
                SyncMethod.entries.forEach { choice ->
                    ChoiceRow(stringResource(choice.label), selected = method == choice, onClick = { method = choice })
                }
            }
        }
        item(key = "connection") {
            RowGroup(stringResource(R.string.sync_group_connection)) {
                // A Workers endpoint only exists after Cloudflare's deploy flow, which also sets the
                // token, so deploying comes before the fields it fills.
                Reveal(visible = method == SyncMethod.Workers) {
                    AppActionRow(
                        label = stringResource(R.string.sync_workers_deploy),
                        supporting = stringResource(
                            R.string.sync_workers_deploy_hint,
                            keepTogether(stringResource(R.string.sync_api_token).plainText()),
                        ),
                        icon = R.drawable.ic_open_in_new,
                        onClick = onDeployToCloudflare,
                    )
                }
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val input = Modifier.fillMaxWidth()
                    val addressLabel = when (method) {
                        SyncMethod.WebDav -> R.string.sync_webdav_url
                        SyncMethod.Workers -> R.string.sync_worker_url
                        SyncMethod.Sftp -> R.string.ssh_address
                    }
                    OutlinedTextField(
                        value = address,
                        onValueChange = { address = it },
                        modifier = input.fieldError(addressProblem(method, address)?.let { stringResource(it) }),
                        label = { Text(stringResource(addressLabel)) },
                        isError = addressProblem(method, address) != null,
                        supportingText = {
                            FieldSupportingText(addressProblem(method, address)?.let { stringResource(it) })
                        },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
                    )
                    Reveal(visible = method == SyncMethod.Workers) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            // Masked; once saved, the field shows dots as its placeholder and typing replaces the token.
                            OutlinedTextField(
                                value = apiToken,
                                onValueChange = { apiToken = it.trim() },
                                modifier = input,
                                label = { Text(stringResource(R.string.sync_api_token)) },
                                placeholder = if (workersTokenSet) { { Text("••••••••••••", Modifier.clearAndSetSemantics {}) } } else null,
                                supportingText = {
                                    FieldSupportingText(
                                        if (workersTokenUnreadable) stringResource(R.string.sync_secret_unreadable) else null,
                                    )
                                },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                            )
                            Reveal(visible = workersTokenSet || workersTokenUnreadable) {
                                ActionTextButton(onClick = onClearWorkersToken) {
                                    Text(stringResource(R.string.sync_secret_clear))
                                }
                            }
                        }
                    }
                    Reveal(visible = method == SyncMethod.Sftp) {
                        OutlinedTextField(
                            value = port,
                            onValueChange = { port = it },
                            modifier = input.fieldError(portProblem(port)?.let { stringResource(it) }),
                            label = { Text(stringResource(R.string.ssh_port)) },
                            isError = portProblem(port) != null,
                            supportingText = {
                                FieldSupportingText(portProblem(port)?.let { stringResource(it) })
                            },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        )
                    }
                    Reveal(visible = method != SyncMethod.Workers) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = username,
                                onValueChange = { username = it },
                                modifier = input.fieldError(
                                    usernameProblem(username)?.takeIf { method == SyncMethod.Sftp }
                                        ?.let { stringResource(it) },
                                ),
                                label = {
                                    Text(stringResource(
                                        if (method == SyncMethod.WebDav) R.string.sync_optional_user else R.string.ssh_username,
                                    ))
                                },
                                isError = method == SyncMethod.Sftp && usernameProblem(username) != null,
                                supportingText = {
                                    FieldSupportingText(
                                        usernameProblem(username)?.takeIf { method == SyncMethod.Sftp }
                                            ?.let { stringResource(it) },
                                    )
                                },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
                            )
                            OutlinedTextField(
                                value = directory,
                                onValueChange = { directory = it },
                                modifier = input,
                                label = { Text(stringResource(R.string.sync_optional_directory)) },
                                supportingText = { FieldSupportingText(null) },
                                singleLine = true,
                            )
                        }
                    }
                    Reveal(visible = method == SyncMethod.WebDav) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = webdavPassword,
                                onValueChange = { webdavPassword = it },
                                modifier = input,
                                label = { Text(stringResource(R.string.sync_webdav_password)) },
                                placeholder = if (webdavPasswordSet) { { Text("••••••••••••", Modifier.clearAndSetSemantics {}) } } else null,
                                supportingText = {
                                    FieldSupportingText(
                                        if (webdavPasswordUnreadable) stringResource(R.string.sync_secret_unreadable) else null,
                                    )
                                },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                            )
                            Reveal(visible = webdavPasswordSet || webdavPasswordUnreadable) {
                                ActionTextButton(onClick = onClearWebdavPassword) {
                                    Text(stringResource(R.string.sync_secret_clear))
                                }
                            }
                        }
                    }
                    Reveal(visible = method == SyncMethod.Sftp) {
                        SshAuthenticationFields(authentication, keys, keyActions) { selection ->
                            authMethod = selection.method
                            keyId = selection.keyId
                        }
                    }
                    FormActions {
                        Button(
                            enabled = config != null && (config != savedFields || secretTyped),
                            onClick = {
                                if (config != null) {
                                    onSave(config)
                                    if (apiToken.isNotBlank()) onSaveWorkersToken(apiToken)
                                    if (webdavPassword.isNotEmpty()) onSaveWebdavPassword(webdavPassword)
                                    // Saved secrets show as dots; emptied fields make the button read "Saved".
                                    apiToken = ""
                                    webdavPassword = ""
                                }
                            },
                            elevation = null,
                        ) {
                            Text(stringResource(if (config != null && config == savedFields && !secretTyped) R.string.sync_config_saved
                            else R.string.save_sync_config))
                        }
                    }
                }
            }
        }
        item(key = "status") {
            // Syncing needs a saved configuration; until then the section does not exist.
            Reveal(visible = saved != null) {
                RowGroup(stringResource(R.string.sync_group_status)) {
                    Column(
                        Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        StateSwap(targetState = status.running, label = "sync status") { running ->
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (running) {
                                    LinearProgressIndicator(Modifier.fillMaxWidth())
                                    Text(stringResource(R.string.sync_running), style = MaterialTheme.typography.bodyMedium)
                                } else {
                                    Text(
                                        syncStatusText(status),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = if (status.outcome is SyncOutcome.Failed) {
                                            MaterialTheme.colorScheme.error
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    )
                                }
                            }
                        }
                        val reportable = (status.outcome as? SyncOutcome.Failed)?.kind
                            ?.takeIf { !status.running && !status.keysSkippedForPassphrase && it.reportable }
                        Reveal(visible = reportable != null && onReportFailure != null) {
                            ActionTextButton(
                                onClick = { reportable?.let { onReportFailure?.invoke(it) } },
                                contentPadding = PaddingValues(vertical = 12.dp),
                            ) {
                                Text(stringResource(R.string.problem_report_entry))
                            }
                        }
                        // Restoring overwrites this device and is the rarer choice, so it stays secondary.
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(enabled = !status.running, onClick = onSyncNow, elevation = null) {
                                Text(stringResource(R.string.sync_now))
                            }
                            ActionTextButton(onClick = onRestoreRemote, enabled = !status.running) {
                                Text(stringResource(R.string.sync_restore))
                            }
                        }
                    }
                    // ListItem's own padding lines the row up with the fields above; nesting it in
                    // the padded column would inset the text twice.
                    SwitchRow(
                        label = stringResource(R.string.sync_auto),
                        checked = autoSyncEnabled,
                        supporting = stringResource(R.string.sync_auto_hint),
                        onChecked = onAutoSyncChanged,
                    )
                }
            }
        }
        item(key = "snapshots") {
            Reveal(visible = saved != null) {
                RowGroup(stringResource(R.string.sync_snapshots)) {
                    StateSwap(
                        targetState = snapshots.isEmpty(),
                        label = "sync snapshots",
                    ) { empty ->
                        if (empty) {
                            EmptyState(
                                icon = R.drawable.ic_history,
                                title = stringResource(R.string.sync_snapshots_empty_title),
                                body = stringResource(R.string.sync_snapshots_empty_body),
                                modifier = Modifier.padding(vertical = 24.dp, horizontal = 16.dp),
                            )
                        } else {
                            // The app's action rows, so each version reads as something to tap and
                            // lines up with the deploy row and the other settings rows.
                            Column {
                                snapshots.forEach { snapshot ->
                                    AppActionRow(
                                        label = facts(
                                            relativeTime(snapshot.at, rememberNow()),
                                            stringResource(
                                                if (snapshot.origin == SyncSnapshotOrigin.Local) {
                                                    R.string.sync_snapshot_origin_local
                                                } else {
                                                    R.string.sync_snapshot_origin_remote
                                                },
                                            ),
                                        ),
                                        supporting = snapshot.sections.map { sectionLabel(it) }
                                            .joinToString(stringResource(R.string.list_separator)),
                                        icon = R.drawable.ic_history,
                                        onClick = { pendingSnapshot = snapshot },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        item(key = "keys") {
            RowGroup(stringResource(R.string.sync_key_sync)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        stringResource(R.string.sync_key_sync_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (keySyncEnabled) {
                            Text(
                                stringResource(R.string.sync_key_sync_set),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            ActionTextButton(onClick = { changePassphrase = true }) {
                                Text(stringResource(R.string.sync_key_sync_change))
                            }
                            ActionTextButton(onClick = onRemoveSyncPassphrase) {
                                Text(stringResource(R.string.sync_key_sync_remove))
                            }
                        } else {
                            // No side padding: the label lines up with the sentence above it.
                            ActionTextButton(
                                onClick = { setupPassphrase = true },
                                contentPadding = PaddingValues(vertical = 12.dp),
                            ) {
                                Text(stringResource(R.string.sync_key_sync_enable))
                            }
                        }
                    }
                }
            }
        }
        extraItems()
    }

    plan?.let { SyncConfirmDialog(it, onConfirm = onConfirmPlan, onDismiss = onDismissPlan) }
    conflicts?.let {
        SyncConflictDialog(it, onResolve = onResolveConflicts, onDismiss = onDismissConflicts)
    }
    pendingSnapshot?.let { snapshot ->
        AlertDialog(
            onDismissRequest = { pendingSnapshot = null },
            title = { Text(stringResource(R.string.sync_snapshot_confirm_title)) },
            text = { Text(stringResource(R.string.sync_snapshot_confirm_body)) },
            dismissButton = {
                ActionTextButton(onClick = { pendingSnapshot = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
            confirmButton = {
                ActionTextButton(
                    onClick = {
                        pendingSnapshot = null
                        onRestoreSnapshot(snapshot.id)
                    },
                ) {
                    Text(stringResource(R.string.sync_snapshot_restore))
                }
            },
        )
    }
    passphraseRequest?.let { SyncPassphraseDialog(it, onAnswer = onPassphrase, onCancel = onCancelPassphrase) }
    if (setupPassphrase || changePassphrase) {
        SyncPassphraseSetupDialog(
            changing = changePassphrase,
            onSubmit = onSubmitPassphrase,
            onDismiss = {
                setupPassphrase = false
                changePassphrase = false
            },
        )
    }
    authRequest?.let { request ->
        SshAuthenticationDialog(
            host = request.host,
            key = request.key,
            flow = request.flow,
            onComplete = onAuthComplete,
            onChangeMethod = onAuthClose,
            onClose = onAuthClose,
        )
    }
}

@Composable
private fun syncStatusText(status: SyncStatus): String {
    val outcome = status.outcome ?: return stringResource(R.string.sync_last_never)
    val at = status.at
    val outcomeText = when (outcome) {
        SyncOutcome.Synced -> stringResource(R.string.sync_result_synced)
        SyncOutcome.Restored -> stringResource(R.string.sync_result_restored)
        SyncOutcome.UpToDate -> stringResource(R.string.sync_result_up_to_date)
        SyncOutcome.Canceled -> stringResource(R.string.sync_result_canceled)
        SyncOutcome.RemoteNewer -> stringResource(R.string.sync_result_remote_newer)
        SyncOutcome.Conflicts -> stringResource(R.string.sync_result_conflicts)
        // The configuration came back; only the keys stayed behind, sealed with another passphrase.
        is SyncOutcome.Failed -> if (status.keysSkippedForPassphrase) {
            stringResource(R.string.sync_keys_skipped)
        } else {
            stringResource(outcome.kind.label)
        }
    }
    return if (at != null && at > 0) {
        facts(stringResource(R.string.sync_last_sync), relativeTime(at, rememberNow()), outcomeText)
    } else {
        outcomeText
    }
}

internal val SyncFailure.label: Int
    get() = when (this) {
        SyncFailure.Network -> R.string.sync_fail_network
        SyncFailure.Auth -> R.string.sync_fail_auth
        SyncFailure.Passphrase -> R.string.sync_fail_passphrase
        SyncFailure.Format -> R.string.sync_fail_format
        SyncFailure.Remote -> R.string.sync_fail_remote
        SyncFailure.Missing -> R.string.sync_fail_missing
        SyncFailure.Local -> R.string.sync_fail_local
        SyncFailure.SecretUnreadable -> R.string.sync_secret_unreadable
        SyncFailure.WorkerNoStorage -> R.string.sync_fail_worker_no_storage
        SyncFailure.WorkerNoToken -> R.string.sync_fail_worker_no_token
        SyncFailure.WorkerBadToken -> R.string.sync_fail_worker_bad_token
        SyncFailure.NeedsInput -> R.string.sync_fail_needs_input
        SyncFailure.RemoteChanged -> R.string.sync_fail_remote_changed
        SyncFailure.Unsupported -> R.string.sync_fail_unsupported
        SyncFailure.WriteDenied -> R.string.sync_fail_write_denied
    }

private fun buildSyncConfiguration(
    method: SyncMethod,
    address: String,
    username: String,
    directory: String,
    port: String,
    authentication: SshAuthentication,
    tokenSet: Boolean,
): SyncConfiguration? {
    val host = address.trim()
    if (host.isEmpty() || addressProblem(method, host) != null) return null
    if (method == SyncMethod.Sftp) {
        if (port.isBlank() || portProblem(port) != null) return null
        if (username.isBlank() || usernameProblem(username) != null || !authentication.isReady) return null
        return SyncConfiguration(method, host, username.trim(), directory.trim(), port.trim().toInt(), authentication)
    }
    return if (method == SyncMethod.Workers) {
        if (!tokenSet) null else SyncConfiguration(method, host)
    } else {
        SyncConfiguration(method, host, username.trim(), directory.trim())
    }
}

/**
 * What is wrong with the address, as the text that says so; null when it is fine or still empty.
 * Sync destinations are https only: cleartext would carry credentials and the encrypted keys
 * file in the open. Tests reach plain-http fakes below the configuration layer.
 */
private fun addressProblem(method: SyncMethod, address: String): Int? {
    val host = address.trim()
    if (host.isEmpty()) return null
    if (method == SyncMethod.Sftp) {
        return R.string.sync_host_invalid.takeIf { host.any { it.isWhitespace() || it == '/' || it == '@' } }
    }
    val uri = try {
        URI(host)
    } catch (e: URISyntaxException) {
        return R.string.sync_url_invalid
    }
    return when {
        !uri.scheme.equals("https", ignoreCase = true) -> R.string.sync_url_https_only
        uri.userInfo != null -> R.string.sync_url_credentials
        uri.host.isNullOrEmpty() -> R.string.sync_url_invalid
        else -> null
    }
}

private fun portProblem(port: String): Int? =
    R.string.sync_port_invalid.takeIf { port.isNotBlank() && port.trim().toIntOrNull()?.takeIf { it in 1..65535 } == null }

private fun usernameProblem(username: String): Int? =
    R.string.sync_user_invalid.takeIf { username.trim().any { it.isWhitespace() || it == '@' } }

/**
 * Failures on the app's or the service's side, worth a problem report. Network, sign-in,
 * passphrase and configuration failures are the person's to fix and the status line says how.
 */
private val SyncFailure.reportable: Boolean
    get() = this == SyncFailure.Format || this == SyncFailure.Remote || this == SyncFailure.Local
