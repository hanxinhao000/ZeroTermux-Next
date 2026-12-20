package dev.zerotermux.ssh.ui

import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.HorizontalDivider
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.common.AppDialog
import dev.zerotermux.common.SelectionMark
import dev.zerotermux.common.StateSwap
import dev.zerotermux.common.rowBleed
import dev.zerotermux.common.actionCheckbox
import dev.zerotermux.common.hiddenWhile
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.AppActionRow
import dev.zerotermux.common.AppIcon
import dev.zerotermux.common.INLINE_PROGRESS_SIZE
import dev.zerotermux.common.HomeGroupHeading
import dev.zerotermux.common.actionRow
import dev.zerotermux.common.keepTogether
import dev.zerotermux.common.relativeTime
import dev.zerotermux.common.stringResource
import dev.zerotermux.environment.ui.DistributionIcon
import dev.zerotermux.ssh.SshAuthMethod
import dev.zerotermux.ssh.SshAuthentication
import dev.zerotermux.ssh.SshHost
import dev.zerotermux.ssh.SshHostDraft
import dev.zerotermux.ssh.SshKey
import dev.zerotermux.ssh.SshKeyActions
import dev.zerotermux.ssh.hasSameEndpoint

internal fun LazyListScope.sshHostItems(
    hosts: List<SshHost>,
    now: Long,
    connectingId: String?,
    onOpenSsh: (String) -> Unit,
    onEditSsh: (String) -> Unit,
    /** Hosts in the home list's selection, or null when it is not selecting. */
    selectedIds: Set<String>?,
    onSelect: (String) -> Unit,
) {
    item(key = "ssh-hosts-title") {
        Box(Modifier.animateItem()) { HomeGroupHeading(stringResource(R.string.ssh_hosts)) }
    }
    itemsIndexed(hosts, key = { _, host -> host.id }) { index, host ->
        SshHostRow(
            host = host,
            now = now,
            connecting = host.id == connectingId,
            first = index == 0,
            last = index == hosts.lastIndex,
            onConnect = { onOpenSsh(host.id) },
            onEdit = { onEditSsh(host.id) },
            selected = selectedIds?.contains(host.id),
            onSelect = { onSelect(host.id) },
            modifier = Modifier.animateItem(),
        )
    }
}

@Composable
internal fun SshHostDialog(
    host: SshHost?,
    hosts: List<SshHost>,
    keys: List<SshKey>,
    keyActions: SshKeyActions,
    onDismiss: () -> Unit,
    onSave: (SshHostDraft) -> Unit,
    /** Deletes the host being edited; null while adding a new one, which has nothing to delete. */
    onDelete: (() -> Unit)? = null,
    /** Opens the Files page on the host being edited; null while adding a new one. */
    onOpenFiles: (() -> Unit)? = null,
) {
    var confirmDelete by rememberSaveable(host?.id) { mutableStateOf(false) }
    var name by rememberSaveable(host?.id) { mutableStateOf(host?.name.orEmpty()) }
    var address by rememberSaveable(host?.id) { mutableStateOf(host?.address.orEmpty()) }
    var username by rememberSaveable(host?.id) { mutableStateOf(host?.username.orEmpty()) }
    var port by rememberSaveable(host?.id) { mutableStateOf(host?.port?.toString() ?: "22") }
    var method by rememberSaveable(host?.id) { mutableStateOf(host?.authentication?.method ?: SshAuthMethod.Password) }
    var keyId by rememberSaveable(host?.id) { mutableStateOf(host?.authentication?.keyId) }
    val authentication = SshAuthentication(method, keyId)
    val endpoint = address.trim()
    val user = username.trim()
    val portNumber = port.trim().toIntOrNull()?.takeIf { it in 1..65535 }
    val validHost = endpoint.isNotEmpty() && endpoint.none { it.isWhitespace() || it == '/' || it == '@' }
    val validUser = user.isNotEmpty() && user.none { it.isWhitespace() || it == '@' }
    val duplicate = portNumber != null &&
        hosts.hasSameEndpoint(host?.id, endpoint, user, portNumber)
    val field = Modifier.fillMaxWidth()

    AppDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (host == null) R.string.add_ssh_host else R.string.edit_ssh_host)) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // The port sits beside the address, so it is always in view and never needs a reveal step.
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(address, { address = it }, modifier = Modifier.weight(1f),
                        label = { Text(stringResource(R.string.ssh_address), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        singleLine = true, isError = endpoint.isNotEmpty() && !validHost,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii,
                            autoCorrectEnabled = false, imeAction = ImeAction.Next))
                    OutlinedTextField(port, { port = it.filter(Char::isDigit).take(5) }, modifier = Modifier.width(88.dp),
                        label = { Text(stringResource(R.string.ssh_port), maxLines = 1) },
                        singleLine = true, isError = port.isNotEmpty() && portNumber == null,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next))
                }
                OutlinedTextField(username, { username = it }, modifier = field,
                    label = { Text(stringResource(R.string.ssh_username)) },
                    singleLine = true, isError = user.isNotEmpty() && !validUser,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii,
                        autoCorrectEnabled = false, imeAction = ImeAction.Next))
                if (duplicate) {
                    Text(
                        stringResource(R.string.ssh_host_duplicate),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                OutlinedTextField(name, { name = it }, modifier = field,
                    label = { Text(stringResource(R.string.ssh_host_name)) }, singleLine = true,
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Next))
                SshAuthenticationFields(authentication, keys, keyActions) { selection ->
                    method = selection.method
                    keyId = selection.keyId
                }
                if (onOpenFiles != null) {
                    AppActionRow(
                        stringResource(R.string.files),
                        onClick = onOpenFiles,
                        icon = R.drawable.ic_folder,
                        modifier = Modifier.rowBleed(),
                    )
                }
                if (onDelete != null) {
                    AppActionRow(
                        stringResource(R.string.ssh_host_delete),
                        onClick = { confirmDelete = true },
                        icon = R.drawable.ic_delete,
                        destructive = true,
                        modifier = Modifier.rowBleed(),
                    )
                }
            }
        },
        dismissButton = {
            ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
        confirmButton = {
            ActionTextButton(
                enabled = validHost && validUser && portNumber != null && authentication.isReady && !duplicate,
                onClick = {
                    if (portNumber != null) {
                        onSave(SshHostDraft(name.trim(), endpoint, user, portNumber, authentication))
                    }
                },
            ) {
                Text(stringResource(R.string.save_ssh_host))
            }
        },
    )
    if (confirmDelete && host != null && onDelete != null) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.ssh_host_delete_title, keepTogether(host.name))) },
            text = { Text(stringResource(R.string.ssh_host_delete_body)) },
            dismissButton = {
                ActionTextButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.cancel)) }
            },
            confirmButton = {
                ActionTextButton(onClick = onDelete, contentColor = MaterialTheme.colorScheme.error) {
                    Text(stringResource(R.string.delete))
                }
            },
        )
    }
}

internal fun SshHost.endpoint(): String {
    if (port == 22) return "$username@$address"
    val endpointAddress = if (':' in address && !address.startsWith('[')) "[$address]" else address
    return "$username@$endpointAddress:$port"
}

/** The host's own system logo once known, the generic server icon before the first connection. */
@Composable
internal fun SshHostIcon(host: SshHost, size: androidx.compose.ui.unit.Dp = 40.dp) {
    val distribution = host.system?.distribution
    if (distribution != null) {
        DistributionIcon(distribution, size)
    } else {
        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
            Box(Modifier.size(size), contentAlignment = Alignment.Center) {
                AppIcon(R.drawable.ic_server, modifier = Modifier.size(size * 0.5f))
            }
        }
    }
}

/** Same layout as an environment row: the body opens the host's settings, the trailing button connects. */
@Composable
private fun SshHostRow(
    host: SshHost,
    now: Long,
    connecting: Boolean,
    first: Boolean,
    last: Boolean,
    onConnect: () -> Unit,
    onEdit: () -> Unit,
    /** Null outside selection; otherwise whether this host is selected. */
    selected: Boolean?,
    onSelect: () -> Unit,
    modifier: Modifier,
) {
    val shape = RoundedCornerShape(
        topStart = if (first) 20.dp else 0.dp, topEnd = if (first) 20.dp else 0.dp,
        bottomStart = if (last) 20.dp else 0.dp, bottomEnd = if (last) 20.dp else 0.dp,
    )
    Surface(modifier = modifier.fillMaxWidth(), shape = shape, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column {
            Row(
                Modifier.fillMaxWidth()
                    .then(
                        if (selected == null) {
                            Modifier.actionRow(
                                onClickLabel = stringResource(R.string.edit_ssh_host_for, host.name),
                                onLongClickLabel = stringResource(R.string.select_item_for, host.name),
                                onLongClick = onSelect,
                                onClick = onEdit,
                            )
                        } else {
                            Modifier.actionCheckbox(checked = selected, onToggle = onSelect)
                        },
                    )
                    .padding(start = 16.dp, end = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SshHostIcon(host)
                ListItem(
                    headlineContent = { Text(host.name) },
                    supportingContent = {
                        Column(Modifier.padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(host.endpoint(), style = MaterialTheme.typography.bodySmall)
                            host.system?.let {
                                Text(keepTogether(it.prettyName), style = MaterialTheme.typography.labelMedium)
                            }
                            Text(
                                host.lastConnectedAt?.let { stringResource(R.string.last_connected, relativeTime(it, now)) }
                                    ?: stringResource(R.string.not_connected_yet),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.weight(1f),
                )
                val connectLabel = stringResource(R.string.connect_to, host.name)
                // Same as environment rows: the button keeps its width in selection so the
                // row does not rewrap, and the circle appears over it.
                Box(contentAlignment = Alignment.CenterEnd) {
                    ActionTextButton(
                        onClick = onConnect,
                        enabled = !connecting,
                        modifier = Modifier.hiddenWhile(selected != null).heightIn(min = 48.dp)
                            .semantics { contentDescription = connectLabel },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        StateSwap(
                            targetState = connecting,
                            contentAlignment = Alignment.Center,
                            label = "ssh connect",
                        ) { isConnecting ->
                            if (isConnecting) {
                                CircularProgressIndicator(Modifier.size(INLINE_PROGRESS_SIZE), strokeWidth = 2.dp)
                            } else {
                                Text(stringResource(R.string.connect), Modifier.clearAndSetSemantics {})
                            }
                        }
                    }
                    SelectionMark(visible = selected != null, checked = selected == true)
                }
            }
            if (!last) {
                HorizontalDivider(
                    modifier = Modifier.padding(start = 72.dp, end = 16.dp),
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f),
                )
            }
        }
    }
}
