package io.zerotermux.next.ssh.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.util.Base64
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import io.zerotermux.next.R
import io.zerotermux.next.common.CenteredList
import io.zerotermux.next.common.ActionIconButton
import io.zerotermux.next.common.ActionTextButton
import io.zerotermux.next.common.AddButton
import io.zerotermux.next.common.AppActionRow
import io.zerotermux.next.common.AppIcon
import io.zerotermux.next.common.SectionHeading
import io.zerotermux.next.common.SegmentOption
import io.zerotermux.next.common.SegmentedChoice
import io.zerotermux.next.common.actionRow
import io.zerotermux.next.common.facts
import io.zerotermux.next.common.keepTogether
import io.zerotermux.next.common.relativeTime
import io.zerotermux.next.common.stringResource
import io.zerotermux.next.environment.ui.HomeGroupHeading
import io.zerotermux.next.ssh.data.SshHost
import io.zerotermux.next.terminal.TerminalBackground
import io.zerotermux.next.terminal.TerminalForeground
import io.zerotermux.next.terminal.TerminalTextStyle

internal enum class SshKeyType(val label: String, val algorithm: String, val securityKey: Boolean) {
    Ed25519("Ed25519", "ssh-ed25519", false),
    Rsa("RSA 4096", "ssh-rsa", false),
    Ed25519Sk("Ed25519-SK", "sk-ssh-ed25519@openssh.com", true),
}

internal enum class SshKeyOrigin(val label: Int) {
    Generated(R.string.ssh_key_generated),
    Imported(R.string.ssh_key_imported),
    Registered(R.string.ssh_key_registered),
}

/**
 * A key the app keeps for SSH and SFTP. The private part never leaves the app; people see the
 * public key and its fingerprint, which is what a server's authorized_keys needs.
 * [passphrase]: the private key is encrypted and asks for it on use. [pin]: the security key asks for its PIN.
 */
internal data class SshKey(
    val id: String,
    val name: String,
    val type: SshKeyType,
    val origin: SshKeyOrigin,
    val passphrase: Boolean,
    val pin: Boolean,
    val createdAt: Long,
    val blob: String,
) {
    val publicKey: String get() = "${type.algorithm} $blob $name"
    val fingerprint: String
        get() = "SHA256:" + Base64.encodeToString(
            MessageDigest.getInstance("SHA-256").digest(Base64.decode(blob, Base64.NO_WRAP)),
            Base64.NO_WRAP or Base64.NO_PADDING,
        )
}

internal val LocalSshKeys = staticCompositionLocalOf<SshKeyStore> { error("SshKeyStore not provided") }

internal class SshKeyStore(private val preferences: SharedPreferences, showExamples: Boolean) {
    private val state = MutableStateFlow(readKeys())
    val keys = state.asStateFlow()
    private val random = SecureRandom()

    init {
        setExamples(showExamples)
    }

    /** Example keys cover each kind: a plain key, a passphrase-protected one and a security key with a PIN. */
    fun setExamples(show: Boolean) {
        val own = state.value.filterNot { it.id.startsWith(EXAMPLE_PREFIX) }
        if (!show) {
            state.value = own
            return
        }
        val now = System.currentTimeMillis()
        val examples = listOf(
            key(EXAMPLE_KEY, "pixel-8", SshKeyType.Ed25519, SshKeyOrigin.Generated, false, false, now - 40 * DAY),
            key(EXAMPLE_PROTECTED_KEY, "work-laptop", SshKeyType.Rsa, SshKeyOrigin.Imported, true, false, now - 120 * DAY),
            key(EXAMPLE_SECURITY_KEY, "YubiKey 5C", SshKeyType.Ed25519Sk, SshKeyOrigin.Registered, false, true, now - 9 * DAY),
        )
        state.value = examples + own
    }

    fun find(id: String?): SshKey? = state.value.find { it.id == id }

    fun generate(name: String, type: SshKeyType, passphrase: Boolean): SshKey =
        add(key(UUID.randomUUID().toString(), name, type, SshKeyOrigin.Generated, passphrase, false))

    fun import(name: String, passphrase: Boolean): SshKey =
        add(key(UUID.randomUUID().toString(), name, SshKeyType.Ed25519, SshKeyOrigin.Imported, passphrase, false))

    fun registerSecurityKey(name: String, pin: Boolean): SshKey =
        add(key(UUID.randomUUID().toString(), name, SshKeyType.Ed25519Sk, SshKeyOrigin.Registered, false, pin))

    fun rename(id: String, name: String) = update(state.value.map { if (it.id == id) it.copy(name = name) else it })

    fun delete(id: String) = update(state.value.filterNot { it.id == id })

    private fun add(key: SshKey): SshKey {
        update(state.value + key)
        return key
    }

    private fun update(keys: List<SshKey>) {
        state.value = keys
        val data = JSONArray()
        keys.filterNot { it.id.startsWith(EXAMPLE_PREFIX) }.forEach {
            data.put(
                JSONObject().put("id", it.id).put("name", it.name).put("type", it.type.name)
                    .put("origin", it.origin.name).put("passphrase", it.passphrase).put("pin", it.pin)
                    .put("createdAt", it.createdAt).put("blob", it.blob),
            )
        }
        preferences.edit { putString("keys", data.toString()) }
    }

    private fun readKeys(): List<SshKey> {
        val data = JSONArray(preferences.getString("keys", "[]"))
        return (0 until data.length()).map { index ->
            val entry = data.getJSONObject(index)
            SshKey(
                id = entry.getString("id"),
                name = entry.getString("name"),
                type = SshKeyType.valueOf(entry.getString("type")),
                origin = SshKeyOrigin.valueOf(entry.getString("origin")),
                passphrase = entry.getBoolean("passphrase"),
                pin = entry.getBoolean("pin"),
                createdAt = entry.getLong("createdAt"),
                blob = entry.getString("blob"),
            )
        }
    }

    /** The prototype makes a well-formed public key blob from random bytes; the runtime core generates real keys. */
    private fun key(
        id: String,
        name: String,
        type: SshKeyType,
        origin: SshKeyOrigin,
        passphrase: Boolean,
        pin: Boolean,
        createdAt: Long = System.currentTimeMillis(),
    ): SshKey {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            fun field(value: ByteArray) {
                out.writeInt(value.size)
                out.write(value)
            }
            field(type.algorithm.toByteArray())
            when (type) {
                SshKeyType.Ed25519 -> field(ByteArray(32).also(random::nextBytes))
                SshKeyType.Rsa -> {
                    field(byteArrayOf(1, 0, 1))
                    field(byteArrayOf(0) + ByteArray(512).also(random::nextBytes))
                }
                SshKeyType.Ed25519Sk -> {
                    field(ByteArray(32).also(random::nextBytes))
                    field("ssh:".toByteArray())
                }
            }
        }
        return SshKey(id, name, type, origin, passphrase, pin, createdAt, Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP))
    }

    companion object {
        const val EXAMPLE_PREFIX = "example-"
        const val EXAMPLE_KEY = "${EXAMPLE_PREFIX}key"
        const val EXAMPLE_PROTECTED_KEY = "${EXAMPLE_PREFIX}protected-key"
        const val EXAMPLE_SECURITY_KEY = "${EXAMPLE_PREFIX}security-key"
        private const val DAY = 24 * 60 * 60 * 1000L
    }
}

internal enum class KeyRequest { Generate, Import, SecurityKey }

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
internal fun SshKeyAddButton(onCreated: (SshKey) -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    var request by rememberSaveable { mutableStateOf<KeyRequest?>(null) }
    Box {
        AddButton(onClick = { expanded = true })
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            KeyRequest.entries.forEach { choice ->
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
    SshKeyCreation(request) { key ->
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

/** Runs one way of adding a key and reports the new key, or null when the person backs out. */
@Composable
internal fun SshKeyCreation(request: KeyRequest?, onFinished: (SshKey?) -> Unit) {
    val store = LocalSshKeys.current
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        onFinished(uri?.let { store.import(keyFileName(context, it), passphrase = false) })
    }
    LaunchedEffect(request) {
        if (request == KeyRequest.Import) picker.launch(arrayOf("*/*"))
    }
    when (request) {
        KeyRequest.Generate -> GenerateKeyDialog(
            onDismiss = { onFinished(null) },
            onGenerate = { name, type, passphrase -> onFinished(store.generate(name, type, passphrase)) },
        )
        KeyRequest.SecurityKey -> RegisterSecurityKeyDialog(
            onDismiss = { onFinished(null) },
            onRegister = { name, pin -> onFinished(store.registerSecurityKey(name, pin)) },
        )
        KeyRequest.Import, null -> Unit
    }
}

private fun keyFileName(context: Context, uri: Uri): String =
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    } ?: uri.lastPathSegment.orEmpty()

private fun defaultKeyName(): String = Build.MODEL.lowercase().replace(' ', '-')

@Composable
private fun GenerateKeyDialog(onDismiss: () -> Unit, onGenerate: (String, SshKeyType, Boolean) -> Unit) {
    var name by rememberSaveable { mutableStateOf(defaultKeyName()) }
    var type by rememberSaveable { mutableStateOf(SshKeyType.Ed25519) }
    var passphrase by rememberSaveable { mutableStateOf("") }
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
                    val types = listOf(SshKeyType.Ed25519, SshKeyType.Rsa)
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
                onClick = { onGenerate(name.trim(), type, passphrase.isNotEmpty()) },
            ) { Text(stringResource(R.string.ssh_key_generate_action)) }
        },
    )
}

/** Registering asks for the name and PIN choice, then for a touch on the key, as ssh-keygen -t ed25519-sk does. */
@Composable
private fun RegisterSecurityKeyDialog(onDismiss: () -> Unit, onRegister: (String, Boolean) -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    var pin by rememberSaveable { mutableStateOf(true) }
    var touching by rememberSaveable { mutableStateOf(false) }
    if (touching) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.ssh_fido_touch)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.ssh_simulated))
                    Text(stringResource(R.string.ssh_fido_touch_body))
                }
            },
            dismissButton = { ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
            confirmButton = {
                ActionTextButton(onClick = { onRegister(name.trim(), pin) }) { Text(stringResource(R.string.ssh_mock_touch)) }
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
    onRename: (String) -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val usedBy = hosts.filter { it.authentication.keyId == key.id }
    var renaming by rememberSaveable { mutableStateOf(false) }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    val now = System.currentTimeMillis()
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
                    ActionTextButton(onClick = {
                        context.getSystemService(ClipboardManager::class.java)
                            .setPrimaryClip(ClipData.newPlainText(key.name, key.publicKey))
                    }) { Text(stringResource(R.string.ssh_copy_public_key)) }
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
                if (usedBy.isEmpty()) {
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
                    if (usedBy.isEmpty()) {
                        stringResource(R.string.ssh_key_delete_body)
                    } else {
                        stringResource(
                            R.string.ssh_key_delete_body_hosts,
                            usedBy.joinToString(stringResource(R.string.list_separator)) { keepTogether(it.name) },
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
