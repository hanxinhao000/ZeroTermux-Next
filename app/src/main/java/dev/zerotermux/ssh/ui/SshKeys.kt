package dev.zerotermux.ssh.ui

import dev.zerotermux.common.rememberCopyConfirmation
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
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
import dev.zerotermux.common.CenteredList
import dev.zerotermux.common.ActionIconButton
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.AddButton
import dev.zerotermux.common.AppActionRow
import dev.zerotermux.common.AppIcon
import dev.zerotermux.common.HomeGroupHeading
import dev.zerotermux.common.SectionHeading
import dev.zerotermux.common.SegmentOption
import dev.zerotermux.common.SegmentedChoice
import dev.zerotermux.common.actionRow
import dev.zerotermux.common.facts
import dev.zerotermux.common.keepTogether
import dev.zerotermux.common.pluralStringResource
import dev.zerotermux.common.relativeTime
import dev.zerotermux.common.stringResource
import dev.zerotermux.common.rememberNow
import dev.zerotermux.ssh.KeyImportResult
import dev.zerotermux.ssh.KeyRequest
import dev.zerotermux.ssh.SECURITY_KEY_TIMEOUT_MS
import dev.zerotermux.ssh.SshAuthenticator
import dev.zerotermux.ssh.SshHost
import dev.zerotermux.ssh.SshKey
import dev.zerotermux.ssh.SshKeyActions
import dev.zerotermux.ssh.SshKeyType
import dev.zerotermux.ssh.offeredKeyRequests
import dev.zerotermux.terminal.TerminalBackground
import dev.zerotermux.terminal.TerminalForeground
import dev.zerotermux.terminal.TerminalTextStyle
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** "Type · passphrase or PIN" for a key row or picker. */
@Composable
internal fun SshKey.summary(): String = facts(
    type.label,
    when {
        passphrase -> stringResource(R.string.ssh_key_has_passphrase)
        pin -> stringResource(R.string.ssh_key_has_pin)
        else -> null
    },
)

@Composable
internal fun SshKeyIcon(key: SshKey, size: androidx.compose.ui.unit.Dp = 40.dp) {
    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
        Box(Modifier.size(size), contentAlignment = Alignment.Center) {
            AppIcon(
                if (key.type.securityKey) R.drawable.ic_security_key else R.drawable.ic_key,
                modifier = Modifier.size(size * 0.5f),
            )
        }
    }
}

/** The "Add" menu of the keys page: generate, import a key file or register a security key. */
@Composable
internal fun SshKeyAddButton(keyActions: SshKeyActions, showExamples: Boolean, onCreated: (SshKey) -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    var request by rememberSaveable { mutableStateOf<KeyRequest?>(null) }
    Box {
        AddButton(onClick = { expanded = true })
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            offeredKeyRequests(showExamples).forEach { choice ->
                DropdownMenuItem(
                    text = { Text(stringResource(choice.label)) },
                    leadingIcon = { AppIcon(choice.icon) },
                    onClick = {
                        expanded = false
                        request = choice
                    },
                )
            }
        }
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
        KeyRequest.SecurityKey -> R.string.ssh_key_register
    }

internal val KeyRequest.icon: Int
    get() = when (this) {
        KeyRequest.Generate -> R.drawable.ic_add
        KeyRequest.Import -> R.drawable.ic_file_import
        KeyRequest.SecurityKey -> R.drawable.ic_security_key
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
    var importError by remember { mutableStateOf<Int?>(null) }

    fun finishImport(uri: android.net.Uri, passphrase: String?) {
        scope.launch {
            when (val result = keyActions.import(uri, passphrase)) {
                is KeyImportResult.Imported -> onFinished(result.key)
                KeyImportResult.WrongPassphrase -> {
                    importUri = uri
                    importPassphrase = ""
                }
                KeyImportResult.Unsupported -> importError = R.string.ssh_key_import_unsupported
                KeyImportResult.UnsupportedCurve -> importError = R.string.ssh_key_import_ecdsa_only
                KeyImportResult.Unreadable -> importError = R.string.ssh_key_import_unreadable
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
                scope.launch { onFinished(runCatching { keyActions.generate(name, type, passphrase) }.getOrNull()) }
            },
        )
        KeyRequest.SecurityKey -> RegisterSecurityKeyDialog(
            authenticator = keyActions.authenticator,
            onDismiss = { onFinished(null) },
            onRegister = { name, pin -> onFinished(keyActions.registerSecurityKey(name, pin)) },
        )
        KeyRequest.Import, null -> Unit
    }

    val passphraseUri = importUri
    if (passphraseUri != null) {
        AlertDialog(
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
    importError?.let { message ->
        AlertDialog(
            onDismissRequest = { importError = null; onFinished(null) },
            text = { Text(stringResource(message)) },
            confirmButton = {
                ActionTextButton(onClick = { importError = null; onFinished(null) }) { Text(stringResource(R.string.close)) }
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
    AlertDialog(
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
                    Text(stringResource(R.string.ssh_key_type), style = MaterialTheme.typography.labelLarge)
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

/** Registering asks for the name and PIN choice, then for a touch on the key, as ssh-keygen -t ed25519-sk does. */
@Composable
private fun RegisterSecurityKeyDialog(
    authenticator: SshAuthenticator,
    onDismiss: () -> Unit,
    onRegister: (String, Boolean) -> Unit,
) {
    var name by rememberSaveable { mutableStateOf("") }
    var pin by rememberSaveable { mutableStateOf(true) }
    var touching by rememberSaveable { mutableStateOf(false) }
    var timedOut by rememberSaveable { mutableStateOf(false) }
    if (touching) {
        // Retrying clears timedOut, which relaunches the wait.
        LaunchedEffect(timedOut) {
            if (timedOut) return@LaunchedEffect
            if (withTimeoutOrNull(SECURITY_KEY_TIMEOUT_MS) { authenticator.keyTouched() } == null) {
                timedOut = true
            } else {
                onRegister(name.trim(), pin)
            }
        }
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(if (timedOut) R.string.ssh_auth_timed_out else R.string.ssh_fido_touch)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        stringResource(
                            if (timedOut) R.string.ssh_key_register_timed_out else R.string.ssh_key_register_touch_body,
                        ),
                    )
                    if (!timedOut) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            },
            dismissButton = { ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
            confirmButton = {
                if (timedOut) {
                    ActionTextButton(onClick = { timedOut = false }) { Text(stringResource(R.string.retry)) }
                }
            },
        )
        return
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.ssh_key_register)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.ssh_key_register_body))
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.ssh_key_name)) },
                    placeholder = { Text("YubiKey") },
                    singleLine = true,
                )
                Row(
                    Modifier.fillMaxWidth().actionRow(onClick = { pin = !pin }),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = pin, onCheckedChange = null, modifier = Modifier.padding(end = 12.dp))
                    Text(stringResource(R.string.ssh_key_require_pin))
                }
            }
        },
        dismissButton = { ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
        confirmButton = {
            ActionTextButton(enabled = name.isNotBlank(), onClick = { touching = true }) {
                Text(stringResource(R.string.ssh_key_register_action))
            }
        },
    )
}

@Composable
internal fun SshKeysPage(
    keys: List<SshKey>,
    hosts: List<SshHost>,
    onOpen: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    CenteredList(modifier) {
        if (keys.isEmpty()) {
            item {
                Text(
                    stringResource(R.string.ssh_keys_empty),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        listOf(false, true).forEach { securityKeys ->
            val group = keys.filter { it.type.securityKey == securityKeys }
            if (group.isNotEmpty()) item(key = "group-$securityKeys") {
                Column(Modifier.animateItem()) {
                    HomeGroupHeading(stringResource(if (securityKeys) R.string.ssh_security_keys else R.string.ssh_key_files))
                    Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                        Column {
                            group.forEach { key ->
                                val used = hosts.count { it.authentication.keyId == key.id }
                                Row(
                                    Modifier.fillMaxWidth().heightIn(min = 72.dp).actionRow(onClick = { onOpen(key.id) })
                                        .padding(horizontal = 16.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                                ) {
                                    SshKeyIcon(key)
                                    Column(Modifier.weight(1f)) {
                                        Text(key.name, style = MaterialTheme.typography.bodyLarge)
                                        Text(
                                            facts(
                                                key.summary(),
                                                if (used > 0) pluralStringResource(R.plurals.ssh_key_used_by, used, used) else null,
                                            ),
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    AppIcon(R.drawable.ic_chevron)
                                }
                            }
                        }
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
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionHeading(stringResource(R.string.ssh_public_key), style = MaterialTheme.typography.titleSmall)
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
                        AnimatedContent(
                            targetState = clipboard.copied == key.publicKey,
                            transitionSpec = { fadeIn(tween(SHORT_UI_TRANSITION_MS)) togetherWith fadeOut(tween(SHORT_UI_TRANSITION_MS)) },
                            label = "copy public key",
                        ) { copied ->
                            Text(stringResource(if (copied) R.string.copied else R.string.ssh_copy_public_key))
                        }
                    }
                }
                SectionHeading(stringResource(R.string.ssh_fingerprint), style = MaterialTheme.typography.titleSmall)
                SelectionContainer {
                    Text(key.fingerprint, style = TerminalTextStyle, color = MaterialTheme.colorScheme.onSurface)
                }
            }
        }
        item(key = "hosts") {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionHeading(stringResource(R.string.ssh_key_hosts), style = MaterialTheme.typography.titleSmall)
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
        item(key = "delete") {
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            AppActionRow(
                stringResource(R.string.ssh_key_delete),
                onClick = { confirmDelete = true },
                icon = R.drawable.ic_delete,
                destructive = true,
            )
        }
    }

    if (renaming) {
        var name by rememberSaveable { mutableStateOf(key.name) }
        AlertDialog(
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
