package dev.zerotermux.ssh.ui

import dev.zerotermux.common.AppDialog
import dev.zerotermux.common.StoredDataUnreadableNotice
import dev.zerotermux.common.rememberCopyConfirmation
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.runtime.key
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import dev.zerotermux.common.StateSwap
import androidx.compose.animation.togetherWith
import androidx.compose.animation.fadeOut
import androidx.compose.animation.fadeIn
import androidx.compose.animation.core.tween
import androidx.compose.animation.AnimatedContent
import android.content.Intent
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.common.AppActionRow
import dev.zerotermux.common.CenteredList
import dev.zerotermux.common.EmptyState
import dev.zerotermux.common.ActionIconButton
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.AddButton
import dev.zerotermux.common.AppActionRow
import dev.zerotermux.common.AppIcon
import dev.zerotermux.common.TRAILING_ICON_SIZE
import dev.zerotermux.common.FieldLabel
import dev.zerotermux.common.RowGroup
import dev.zerotermux.common.SectionHeading
import dev.zerotermux.common.SegmentOption
import dev.zerotermux.common.SegmentedChoice
import dev.zerotermux.common.facts
import dev.zerotermux.common.keepTogether
import dev.zerotermux.common.pluralStringResource
import dev.zerotermux.common.relativeTime
import dev.zerotermux.common.stringResource
import dev.zerotermux.common.rememberNow
import dev.zerotermux.common.rowBleed
import dev.zerotermux.ssh.KeyImportResult
import dev.zerotermux.ssh.KeyRequest
import dev.zerotermux.ssh.SshHost
import dev.zerotermux.ssh.SshKey
import dev.zerotermux.ssh.SshKeyActions
import dev.zerotermux.ssh.SshKeyType
import dev.zerotermux.terminal.TerminalBackground
import dev.zerotermux.terminal.TerminalForeground
import dev.zerotermux.terminal.TerminalTextStyle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** "Type · passphrase" for a key row or picker. */
@Composable
internal fun SshKey.summary(): String = facts(
    type.label,
    passphrase.takeIf { it }?.let { stringResource(R.string.ssh_key_has_passphrase) },
)

@Composable
internal fun SshKeyIcon(key: SshKey, size: androidx.compose.ui.unit.Dp = 40.dp) {
    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
        Box(Modifier.size(size), contentAlignment = Alignment.Center) {
            AppIcon(
                R.drawable.ic_key,
                modifier = Modifier.size(size * 0.5f),
            )
        }
    }
}

/** The "Add" dialog of the keys page: generate a key or import a key file. */
@Composable
internal fun SshKeyAddButton(keyActions: SshKeyActions, onCreated: (SshKey) -> Unit) {
    var choosing by rememberSaveable { mutableStateOf(false) }
    var request by rememberSaveable { mutableStateOf<KeyRequest?>(null) }
    AddButton(onClick = { choosing = true })
    if (choosing) {
        AlertDialog(
            onDismissRequest = { choosing = false },
            title = { Text(stringResource(R.string.ssh_key_add)) },
            text = {
                Column(Modifier.rowBleed()) {
                    KeyRequest.entries.forEach { choice ->
                        AppActionRow(
                            label = stringResource(choice.label),
                            onClick = {
                                choosing = false
                                request = choice
                            },
                            icon = choice.icon,
                        )
                    }
                }
            },
            confirmButton = {
                ActionTextButton(onClick = { choosing = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
    SshKeyCreation(request, keyActions) { key ->
        request = null
        if (key != null) onCreated(key)
    }
}

internal val KeyRequest.label: Int
    get() = when (this) {
        KeyRequest.Generate -> R.string.ssh_key_generate
        KeyRequest.Import -> R.string.ssh_key_import
    }

internal val KeyRequest.icon: Int
    get() = when (this) {
        KeyRequest.Generate -> R.drawable.ic_add
        KeyRequest.Import -> R.drawable.ic_file_import
    }

/**
 * Runs one way of adding a key and reports the new key, or null when the person backs out.
 * Generating and importing are real store calls now, so they run on a coroutine; an encrypted
 * import file asks for its passphrase again, and an unreadable or unsupported file explains
 * itself before the flow ends.
 */
@Composable
internal fun SshKeyCreation(request: KeyRequest?, keyActions: SshKeyActions, onFinished: (SshKey?) -> Unit) {
    val scope = rememberCoroutineScope()
    var importUri by remember { mutableStateOf<android.net.Uri?>(null) }
    var importPassphrase by remember { mutableStateOf("") }
    var actionError by remember { mutableStateOf<Int?>(null) }

    fun finishImport(uri: android.net.Uri, passphrase: String?) {
        scope.launch {
            when (val result = keyActions.import(uri, passphrase)) {
                is KeyImportResult.Imported -> onFinished(result.key)
                KeyImportResult.WrongPassphrase -> {
                    importUri = uri
                    importPassphrase = ""
                }
                KeyImportResult.Unsupported -> actionError = R.string.ssh_key_import_unsupported
                KeyImportResult.UnsupportedCurve -> actionError = R.string.ssh_key_import_ecdsa_only
                KeyImportResult.Unreadable -> actionError = R.string.ssh_key_import_unreadable
            }
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { finishImport(it, null) } ?: onFinished(null)
    }
    LaunchedEffect(request) {
        if (request == KeyRequest.Import) picker.launch(arrayOf("*/*"))
    }
    when (request) {
        KeyRequest.Generate -> GenerateKeyDialog(
            onDismiss = { onFinished(null) },
            onGenerate = { name, type, passphrase ->
                scope.launch {
                    try {
                        onFinished(keyActions.generate(name, type, passphrase))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (e: Exception) {
                        // Generation can fail at the crypto provider or the keystore;
                        // the dialog explains it instead of closing like a cancel.
                        actionError = R.string.ai_fail_unexpected
                    }
                }
            },
        )
        KeyRequest.Import, null -> Unit
    }

    val passphraseUri = importUri
    if (passphraseUri != null) {
        AppDialog(
            onDismissRequest = { importUri = null; onFinished(null) },
            title = { Text(stringResource(R.string.ssh_passphrase_prompt)) },
            text = {
                OutlinedTextField(
                    value = importPassphrase,
                    onValueChange = { importPassphrase = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.ssh_passphrase_label)) },
                    supportingText = { Text(stringResource(R.string.ssh_passphrase_wrong)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                )
            },
            dismissButton = { ActionTextButton(onClick = { importUri = null; onFinished(null) }) { Text(stringResource(R.string.cancel)) } },
            confirmButton = {
                ActionTextButton(
                    enabled = importPassphrase.isNotEmpty(),
                    onClick = {
                        val entered = importPassphrase
                        importUri = null
                        finishImport(passphraseUri, entered)
                    },
                ) { Text(stringResource(R.string.ssh_continue)) }
            },
        )
    }
    actionError?.let { message ->
        AlertDialog(
            onDismissRequest = { actionError = null; onFinished(null) },
            title = { Text(stringResource(R.string.ssh_key_error_title)) },
            text = { Text(stringResource(message)) },
            confirmButton = {
                ActionTextButton(onClick = { actionError = null; onFinished(null) }) { Text(stringResource(R.string.close)) }
            },
        )
    }
}

private fun defaultKeyName(): String = Build.MODEL.lowercase().replace(' ', '-')

@Composable
private fun GenerateKeyDialog(onDismiss: () -> Unit, onGenerate: (String, SshKeyType, String?) -> Unit) {
    var name by rememberSaveable { mutableStateOf(defaultKeyName()) }
    var type by rememberSaveable { mutableStateOf(SshKeyType.EcdsaP384) }
    // The passphrase must not end up in saved instance state, so it uses remember rather than rememberSaveable.
    var passphrase by remember { mutableStateOf("") }
    AppDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.ssh_key_generate)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.ssh_key_name)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
                )
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    FieldLabel(stringResource(R.string.ssh_key_type))
                    val types = listOf(SshKeyType.EcdsaP384, SshKeyType.Ed25519, SshKeyType.Rsa)
                    SegmentedChoice(
                        options = types.map { SegmentOption(it.label) },
                        selected = types.indexOf(type),
                        onSelect = { type = types[it] },
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    )
                }
                OutlinedTextField(
                    value = passphrase,
                    onValueChange = { passphrase = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.ssh_key_passphrase_optional)) },
                    supportingText = { Text(stringResource(R.string.ssh_key_passphrase_purpose)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                )
            }
        },
        dismissButton = { ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
        confirmButton = {
            ActionTextButton(
                enabled = name.isNotBlank(),
                onClick = { onGenerate(name.trim(), type, passphrase.takeIf { it.isNotEmpty() }) },
            ) { Text(stringResource(R.string.ssh_key_generate_action)) }
        },
    )
}

@Composable
internal fun SshKeysPage(
    keys: List<SshKey>,
    hosts: List<SshHost>,
    onOpen: (String) -> Unit,
    modifier: Modifier = Modifier,
    /** The saved keys could not be read; the store keeps them untouched and takes no new ones. */
    unreadable: Boolean = false,
    onReport: (() -> Unit)? = null,
) {
    CenteredList(modifier) {
        if (unreadable) {
            item(key = "unreadable") {
                StoredDataUnreadableNotice(
                    title = stringResource(R.string.ssh_keys_unreadable_title),
                    body = stringResource(R.string.ssh_keys_unreadable_body),
                    onReport = onReport,
                    modifier = Modifier.animateItem(),
                )
            }
        } else if (keys.isEmpty()) {
            item(key = "empty") {
                Box(Modifier.animateItem().padding(start = 16.dp, top = 48.dp, end = 16.dp)) {
                    EmptyState(
                        icon = R.drawable.ic_key,
                        title = stringResource(R.string.ssh_keys_empty_title),
                        body = stringResource(R.string.ssh_keys_empty_body),
                    )
                }
            }
        }
        if (keys.isNotEmpty()) item(key = "keys") {
            RowGroup(
                title = null,
                modifier = Modifier.animateItem().animateContentSize(tween(SHORT_UI_TRANSITION_MS)),
            ) {
                keys.forEach { key ->
                    key(key.id) {
                        val used = hosts.count { it.authentication.keyId == key.id }
                        AppActionRow(
                            label = key.name,
                            onClick = { onOpen(key.id) },
                            leading = { SshKeyIcon(key) },
                            supporting = facts(
                                key.summary(),
                                if (used > 0) pluralStringResource(R.plurals.ssh_key_used_by, used, used) else null,
                            ),
                            trailing = { AppIcon(R.drawable.ic_chevron, modifier = Modifier.size(TRAILING_ICON_SIZE)) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun SshKeyDetailPage(
    key: SshKey,
    hosts: List<SshHost>,
    /** Whether SFTP sync signs in with this key; deleting the key clears it there too. */
    usedBySync: Boolean,
    onRename: (String) -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val clipboard = rememberCopyConfirmation(context)
    val usedBy = hosts.filter { it.authentication.keyId == key.id }
    val syncName = stringResource(R.string.ssh_key_used_by_sync)
    val userNames = usedBy.map { it.name } + listOfNotNull(syncName.takeIf { usedBySync })
    var renaming by rememberSaveable { mutableStateOf(false) }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    val now = rememberNow()
    CenteredList(modifier) {
        item(key = "identity") {
            Row(
                Modifier.padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SshKeyIcon(key, size = 56.dp)
                Column(Modifier.weight(1f)) {
                    SectionHeading(key.name, style = MaterialTheme.typography.headlineSmall)
                    Text(
                        facts(key.summary(), stringResource(key.origin.label, relativeTime(key.createdAt, now))),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                ActionIconButton(onClick = { renaming = true }) {
                    AppIcon(R.drawable.ic_edit, description = stringResource(R.string.rename))
                }
            }
        }
        item(key = "public") {
            RowGroup(stringResource(R.string.ssh_public_key)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(R.string.ssh_public_key_purpose),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Surface(shape = RoundedCornerShape(12.dp), color = TerminalBackground) {
                        SelectionContainer {
                            Text(
                                key.publicKey,
                                modifier = Modifier.fillMaxWidth().padding(12.dp),
                                style = TerminalTextStyle,
                                color = TerminalForeground,
                                maxLines = 4,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        ActionTextButton(onClick = {
                            val share = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, key.publicKey)
                            context.startActivity(Intent.createChooser(share, null))
                        }) { Text(stringResource(R.string.share)) }
                        ActionTextButton(onClick = { clipboard.copy(key.name, key.publicKey) }) {
                            StateSwap(
                                targetState = clipboard.copied == key.publicKey,
                                label = "copy public key",
                            ) { copied ->
                                Text(stringResource(if (copied) R.string.copied else R.string.ssh_copy_public_key))
                            }
                        }
                    }
                }
            }
        }
        item(key = "fingerprint") {
            RowGroup(stringResource(R.string.ssh_fingerprint)) {
                SelectionContainer {
                    Text(
                        key.fingerprint,
                        modifier = Modifier.padding(16.dp),
                        style = TerminalTextStyle,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
        item(key = "hosts") {
            RowGroup(stringResource(R.string.ssh_key_hosts)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (userNames.isEmpty()) {
                        Text(
                            stringResource(R.string.ssh_key_hosts_none),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        usedBy.forEach { host ->
                            Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                                SshHostIcon(host, size = 32.dp)
                                Text(facts(host.name, "${host.username}@${host.address}"), style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                        if (usedBySync) {
                            Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) { AppIcon(R.drawable.ic_cloud_upload) }
                                Text(syncName, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            }
        }
        item(key = "delete") {
            RowGroup(title = null) {
                AppActionRow(
                    stringResource(R.string.ssh_key_delete),
                    onClick = { confirmDelete = true },
                    icon = R.drawable.ic_delete,
                    destructive = true,
                )
            }
        }
    }

    if (renaming) {
        var name by rememberSaveable { mutableStateOf(key.name) }
        AppDialog(
            onDismissRequest = { renaming = false },
            title = { Text(stringResource(R.string.rename)) },
            text = {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.ssh_key_name)) },
                    singleLine = true,
                )
            },
            dismissButton = { ActionTextButton(onClick = { renaming = false }) { Text(stringResource(R.string.cancel)) } },
            confirmButton = {
                ActionTextButton(enabled = name.isNotBlank() && name.trim() != key.name, onClick = {
                    renaming = false
                    onRename(name.trim())
                }) { Text(stringResource(R.string.save)) }
            },
        )
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.ssh_key_delete_title, key.name)) },
            text = {
                Text(
                    if (userNames.isEmpty()) {
                        stringResource(R.string.ssh_key_delete_body)
                    } else {
                        stringResource(
                            R.string.ssh_key_delete_body_hosts,
                            userNames.joinToString(stringResource(R.string.list_separator)) { keepTogether(it) },
                        )
                    },
                )
            },
            dismissButton = { ActionTextButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.cancel)) } },
            confirmButton = {
                ActionTextButton(
                    onClick = {
                        confirmDelete = false
                        onDelete()
                    },
                    contentColor = MaterialTheme.colorScheme.error,
                ) { Text(stringResource(R.string.action_delete)) }
            },
        )
    }
}
