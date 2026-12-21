package dev.zerotermux.environment.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.runtime.key
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.common.ActionIconButton
import dev.zerotermux.common.AppDialog
import dev.zerotermux.common.rowBleed
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.AppActionRow
import dev.zerotermux.common.AppIcon
import dev.zerotermux.common.CenteredList
import dev.zerotermux.common.ChoiceRow
import dev.zerotermux.common.FieldSupportingText
import dev.zerotermux.common.Reveal
import dev.zerotermux.common.RowGroup
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import dev.zerotermux.common.SectionHeading
import dev.zerotermux.common.StoredDataUnreadableNotice
import dev.zerotermux.common.CheckRow
import dev.zerotermux.common.facts
import dev.zerotermux.common.SwitchRow
import dev.zerotermux.common.keepTogether
import dev.zerotermux.common.pluralStringResource
import dev.zerotermux.common.stringResource
import dev.zerotermux.common.fieldError
import dev.zerotermux.environment.DirectoryBind
import dev.zerotermux.environment.ROOTFS_RUNTIMES
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.RuntimeProfileActions
import dev.zerotermux.environment.isSharedStoragePath
import dev.zerotermux.environment.isValidBindGuest
import dev.zerotermux.environment.sharedStorageNeedsGrant
import dev.zerotermux.environment.parseDnsServers

@Composable
internal fun profileName(profile: RuntimeProfile): String =
    profile.name ?: stringResource(R.string.runtime_profile_default)

/**
 * The "Configuration" row of an environment, when creating it and on its details page: shows the
 * profile in use and opens a picker of the runtime's profiles, where one can also be created or
 * edited on the spot without going to Settings. With no [actions] (the saved profiles cannot be
 * read) it only picks among the profiles shown.
 */
@Composable
internal fun RuntimeProfileField(
    runtime: RuntimeKind,
    selectedId: String?,
    profiles: List<RuntimeProfile>,
    /** How many environments use each profile id; defaults count environments without a profile. */
    usage: Map<String, Int>,
    actions: RuntimeProfileActions?,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    /** An icon for rows that sit among other icon rows, such as the details page's manage group. */
    icon: Int? = null,
    /** Opens the profile detail page for editing an existing profile or creating a new one. */
    onEditProfile: ((id: String, runtime: RuntimeKind?) -> Unit)? = null,
) {
    val options = profiles.filter { it.runtime == runtime }
    val selected = options.firstOrNull { it.id == selectedId } ?: options.firstOrNull { it.builtIn } ?: return
    var picking by rememberSaveable { mutableStateOf(false) }
    val canEdit = actions != null && onEditProfile != null
    AppActionRow(
        label = stringResource(R.string.runtime_profile),
        value = profileName(selected),
        onClick = { picking = true },
        modifier = modifier,
        icon = icon,
    )
    if (picking) {
        AlertDialog(
            onDismissRequest = { picking = false },
            title = { Text(stringResource(R.string.runtime_profile)) },
            text = {
                Column(Modifier.rowBleed().verticalScroll(rememberScrollState()).selectableGroup()) {
                    options.forEach { profile ->
                        ChoiceRow(
                            label = profileName(profile),
                            selected = profile.id == selected.id,
                            onClick = {
                                onSelect(profile.id)
                                picking = false
                            },
                            supporting = usageText(usage[profile.id] ?: 0),
                            trailingContent = if (canEdit) {
                                {
                                    ActionIconButton(
                                        onClick = {
                                            picking = false
                                            onEditProfile(profile.id, null)
                                        },
                                    ) {
                                        AppIcon(
                                            R.drawable.ic_edit,
                                            description = stringResource(R.string.runtime_profile_edit_named, profileName(profile)),
                                        )
                                    }
                                }
                            } else null,
                        )
                    }
                    if (canEdit) {
                        AppActionRow(
                            stringResource(R.string.runtime_profile_new),
                            onClick = {
                                picking = false
                                onEditProfile(actions.newId(), runtime)
                            },
                            icon = R.drawable.ic_add,
                        )
                    }
                }
            },
            confirmButton = {
                ActionTextButton(onClick = { picking = false }) { Text(stringResource(R.string.close)) }
            },
        )
    }
}

@Composable
private fun usageText(count: Int): String? =
    if (count == 0) null else pluralStringResource(R.plurals.runtime_profile_used_by, count, count)

/** Settings > Runtime configurations: every runtime's profiles, with a way to add one to each. */
@Composable
internal fun RuntimeProfilesPage(
    profiles: List<RuntimeProfile>,
    usage: Map<String, Int>,
    actions: RuntimeProfileActions,
    onOpenProfile: (id: String, runtime: RuntimeKind?) -> Unit,
    modifier: Modifier = Modifier,
    /** The saved profiles could not be read; the store keeps them untouched and takes no edits. */
    unreadable: Boolean = false,
    onReport: (() -> Unit)? = null,
) {
    CenteredList(modifier) {
        if (unreadable) {
            item(key = "unreadable") {
                StoredDataUnreadableNotice(
                    title = stringResource(R.string.runtime_profiles_unreadable_title),
                    body = stringResource(R.string.runtime_profiles_unreadable_body),
                    onReport = onReport,
                    modifier = Modifier.animateItem(),
                )
            }
            return@CenteredList
        }
        ROOTFS_RUNTIMES.forEach { runtime ->
            item(key = runtime.name) {
                RowGroup(
                    stringResource(runtime.label),
                    modifier = Modifier.animateItem().animateContentSize(tween(SHORT_UI_TRANSITION_MS)),
                ) {
                    profiles.filter { it.runtime == runtime }.forEach { profile ->
                        key(profile.id) {
                            AppActionRow(
                                profileName(profile),
                                onClick = { onOpenProfile(profile.id, null) },
                                supporting = usageText(usage[profile.id] ?: 0),
                            )
                        }
                    }
                    AppActionRow(
                        stringResource(R.string.runtime_profile_new),
                        onClick = { onOpenProfile(actions.newId(), runtime) },
                        icon = R.drawable.ic_add,
                    )
                }
            }
        }
    }
}

/**
 * Edits one profile as a secondary page, since a chroot profile has many settings. Only the
 * settings its runtime uses are shown. Saving is explicit; navigating back discards changes.
 */
@Composable
internal fun RuntimeProfileDetailPage(
    initial: RuntimeProfile,
    profiles: List<RuntimeProfile>,
    usage: Map<String, Int>,
    actions: RuntimeProfileActions,
    onSaved: (profile: RuntimeProfile, isNew: Boolean) -> Unit,
    onDeleted: () -> Unit,
    /** Whether "All files access" is granted; without it PRoot and chroot-ng cannot read the phone's storage. */
    storageAccess: Boolean,
    modifier: Modifier = Modifier,
) {
    var currentInitial by rememberSaveable(initial.id) { mutableStateOf(initial) }
    val isNew = profiles.none { it.id == currentInitial.id }
    val usedBy = usage[currentInitial.id] ?: 0
    var draft by rememberSaveable(currentInitial.id) { mutableStateOf(currentInitial) }
    var dnsText by rememberSaveable(currentInitial.id) { mutableStateOf(currentInitial.dns.joinToString(", ")) }
    var memoryText by rememberSaveable(currentInitial.id) { mutableStateOf(currentInitial.memoryLimitMb?.toString().orEmpty()) }
    var cpuText by rememberSaveable(currentInitial.id) { mutableStateOf(currentInitial.cpuLimitPercent?.toString().orEmpty()) }
    var addingBind by rememberSaveable { mutableStateOf(false) }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    val memory = memoryText.trim().takeIf { it.isNotEmpty() }?.toIntOrNull()
    val cpu = cpuText.trim().takeIf { it.isNotEmpty() }?.toIntOrNull()
    val numbersValid = (memoryText.isBlank() || (memory != null && memory > 0)) &&
        (cpuText.isBlank() || (cpu != null && cpu in 1..100))
    // Null while the text holds an entry that is not an IP address; saving is
    // refused rather than writing a resolv.conf the resolver cannot use.
    val dnsServers = parseDnsServers(dnsText)
    val canSave = (currentInitial.builtIn || !draft.name.isNullOrBlank()) && numbersValid && dnsServers != null
    fun result() = draft.copy(
        name = if (currentInitial.builtIn) null else draft.name?.trim(),
        dns = dnsServers.orEmpty(),
        memoryLimitMb = memory,
        cpuLimitPercent = cpu,
        // The engine sets a host name only inside its own namespace, so it is dropped without one.
        hostname = draft.hostname?.trim()?.takeIf { it.isNotEmpty() && draft.isolate },
    )
    val chroot = currentInitial.runtime == RuntimeKind.Chroot
    // Without the grant the phone's storage is unreadable to these runtimes, so its switch and
    // the directories bound from it do not appear; the saved values return with the grant.
    val storageUsable = storageAccess || !currentInitial.runtime.sharedStorageNeedsGrant
    val copyName = stringResource(
        R.string.runtime_profile_copy_name,
        draft.name?.takeIf { it.isNotBlank() } ?: stringResource(R.string.runtime_profile_default),
    )

    CenteredList(modifier.fillMaxSize()) {
        item(key = "header") {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    SectionHeading(
                        stringResource(if (isNew) R.string.runtime_profile_new else R.string.runtime_profile_edit),
                        style = MaterialTheme.typography.headlineSmall,
                    )
                    Text(
                        stringResource(currentInitial.runtime.label),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                ActionTextButton(
                    onClick = {
                        val saved = result()
                        actions.save(saved)
                        onSaved(saved, isNew)
                    },
                    enabled = canSave,
                ) {
                    Text(stringResource(R.string.save))
                }
            }
        }
        item(key = "name") {
            // Texts and fields take the rows' 16 dp inset, so the page keeps one left edge.
            Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (currentInitial.builtIn) {
                    Text(stringResource(R.string.runtime_profile_default), style = MaterialTheme.typography.titleMedium)
                } else {
                    OutlinedTextField(
                        value = draft.name.orEmpty(),
                        onValueChange = { draft = draft.copy(name = it) },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.runtime_profile_name)) },
                        supportingText = { FieldSupportingText(null) },
                        singleLine = true,
                    )
                }
                // Profiles are shared on purpose; saying how widely keeps an edit from surprising anyone.
                if (usedBy > 1) {
                    Text(
                        pluralStringResource(R.plurals.runtime_profile_shared, usedBy, usedBy),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        // chroot-ng has no switch of its own here, so without the grant the card has nothing to hold.
        if (storageUsable || currentInitial.runtime != RuntimeKind.ChrootNg) item {
            RowGroup(title = null) {
                if (storageUsable) {
                    SwitchRow(
                        label = stringResource(R.string.profile_storage),
                        supporting = stringResource(R.string.profile_storage_body),
                        checked = draft.sharedStorage,
                        onChecked = { draft = draft.copy(sharedStorage = it) },
                    )
                }
                if (currentInitial.runtime == RuntimeKind.PRoot) {
                    SwitchRow(
                        label = stringResource(R.string.profile_fake_root),
                        supporting = stringResource(R.string.profile_fake_root_body),
                        checked = draft.fakeRoot,
                        onChecked = { draft = draft.copy(fakeRoot = it) },
                    )
                }
                if (chroot) {
                    SwitchRow(
                        label = stringResource(R.string.profile_isolate),
                        supporting = stringResource(R.string.profile_isolate_body),
                        checked = draft.isolate,
                        onChecked = { draft = draft.copy(isolate = it) },
                    )
                    SwitchRow(
                        label = stringResource(R.string.profile_read_only_root),
                        supporting = stringResource(R.string.profile_read_only_root_body),
                        checked = draft.readOnlyRoot,
                        onChecked = { draft = draft.copy(readOnlyRoot = it) },
                    )
                }
            }
        }
        item(key = "binds") {
            RowGroup(
                stringResource(R.string.profile_binds),
                modifier = Modifier.animateItem().animateContentSize(tween(SHORT_UI_TRANSITION_MS)),
            ) {
                draft.binds.filter { storageUsable || !isSharedStoragePath(it.host) }.forEach { bind ->
                    key(bind.host to bind.guest) {
                        ListItem(
                            headlineContent = { Text(keepTogether(bind.guest)) },
                            supportingContent = {
                                Text(
                                    facts(
                                        bind.host,
                                        stringResource(R.string.profile_bind_read_only).takeIf { bind.readOnly },
                                    ),
                                )
                            },
                            trailingContent = {
                                ActionIconButton(onClick = { draft = draft.copy(binds = draft.binds - bind) }) {
                                    AppIcon(R.drawable.ic_delete, description = stringResource(R.string.profile_bind_remove, bind.guest))
                                }
                            },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        )
                    }
                }
                AppActionRow(stringResource(R.string.profile_bind_add), onClick = { addingBind = true }, icon = R.drawable.ic_add)
            }
        }
        item {
            Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = dnsText,
                    onValueChange = { dnsText = it },
                    modifier = Modifier.fieldError(
                        if (dnsText.isNotBlank() && dnsServers == null) stringResource(R.string.profile_dns_invalid) else null,
                    ).fillMaxWidth(),
                    label = { Text(stringResource(R.string.profile_dns)) },
                    placeholder = { Text(stringResource(R.string.profile_dns_hint)) },
                    isError = dnsText.isNotBlank() && dnsServers == null,
                    supportingText = {
                        FieldSupportingText(
                            if (dnsText.isNotBlank() && dnsServers == null) {
                                stringResource(R.string.profile_dns_invalid)
                            } else null,
                        )
                    },
                    singleLine = true,
                )
                Reveal(visible = chroot) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        NumberField(memoryText, { memoryText = it }, R.string.profile_memory)
                        NumberField(cpuText, { cpuText = it }, R.string.profile_cpu)
                        // A host name only exists inside separate namespaces, so the field follows that switch.
                        Reveal(visible = draft.isolate) {
                            OutlinedTextField(
                                value = draft.hostname.orEmpty(),
                                onValueChange = { draft = draft.copy(hostname = it) },
                                modifier = Modifier.fillMaxWidth(),
                                label = { Text(stringResource(R.string.profile_hostname)) },
                                supportingText = { FieldSupportingText(null) },
                                placeholder = { Text(stringResource(R.string.profile_hostname_hint)) },
                                singleLine = true,
                            )
                        }
                    }
                }
            }
        }
        if (!isNew) {
            item {
                Column {
                    AppActionRow(
                        stringResource(R.string.runtime_profile_copy),
                        onClick = { currentInitial = result().copy(id = actions.newId(), name = copyName) },
                        icon = R.drawable.ic_add,
                    )
                    if (!currentInitial.builtIn) {
                        AppActionRow(
                            stringResource(R.string.runtime_profile_delete),
                            onClick = { confirmDelete = true },
                            icon = R.drawable.ic_delete,
                            destructive = true,
                        )
                    }
                }
            }
        }
    }

    if (addingBind) {
        BindDialog(
            storageUsable = storageUsable,
            onDismiss = { addingBind = false },
            onAdd = {
                draft = draft.copy(binds = draft.binds + it)
                addingBind = false
            },
        )
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.runtime_profile_delete_confirm, keepTogether(profileName(currentInitial)))) },
            text = { Text(stringResource(R.string.runtime_profile_delete_body)) },
            dismissButton = { ActionTextButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.cancel)) } },
            confirmButton = {
                ActionTextButton(
                    onClick = {
                        confirmDelete = false
                        actions.delete(currentInitial.id)
                        onDeleted()
                    },
                    contentColor = MaterialTheme.colorScheme.error,
                ) {
                    Text(stringResource(R.string.delete))
                }
            },
        )
    }
}

@Composable
private fun NumberField(value: String, onChange: (String) -> Unit, label: Int) {
    OutlinedTextField(
        value = value,
        onValueChange = { text -> onChange(text.filter { it.isDigit() }) },
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(label)) },
        supportingText = { FieldSupportingText(null) },
        placeholder = { Text(stringResource(R.string.profile_no_limit)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        singleLine = true,
    )
}

@Composable
private fun BindDialog(storageUsable: Boolean, onDismiss: () -> Unit, onAdd: (DirectoryBind) -> Unit) {
    var host by rememberSaveable { mutableStateOf("") }
    var guest by rememberSaveable { mutableStateOf("") }
    var readOnly by rememberSaveable { mutableStateOf(false) }
    // Both are absolute paths; the guest one additionally cannot be the
    // container's root — ruri rejects "/" at launch and mounting over it would
    // hide the whole rootfs anyway.
    val guestValid = isValidBindGuest(guest.trim())
    // A directory in the phone's storage would be bound but unreadable without the grant.
    val hostUnreadable = !storageUsable && isSharedStoragePath(host.trim())
    val valid = host.trim().startsWith("/") && guestValid && !hostUnreadable
    AppDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.profile_bind_add)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = host,
                    onValueChange = { host = it },
                    modifier = Modifier.fieldError(
                        stringResource(R.string.profile_bind_host_needs_storage).takeIf { hostUnreadable },
                    ).fillMaxWidth(),
                    label = { Text(stringResource(R.string.profile_bind_host)) },
                    isError = hostUnreadable,
                    supportingText = {
                        FieldSupportingText(stringResource(R.string.profile_bind_host_needs_storage).takeIf { hostUnreadable })
                    },
                    placeholder = { Text("/sdcard/Projects") },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = guest,
                    onValueChange = { guest = it },
                    modifier = Modifier.fieldError(
                        if (guest.isNotBlank() && !guestValid) stringResource(R.string.profile_bind_guest_invalid) else null,
                    ).fillMaxWidth(),
                    label = { Text(stringResource(R.string.profile_bind_guest)) },
                    placeholder = { Text("/root/projects") },
                    isError = guest.isNotBlank() && !guestValid,
                    supportingText = {
                        FieldSupportingText(
                            if (guest.isNotBlank() && !guestValid) {
                                stringResource(R.string.profile_bind_guest_invalid)
                            } else null,
                        )
                    },
                    singleLine = true,
                )
                CheckRow(
                    label = stringResource(R.string.profile_bind_read_only),
                    checked = readOnly,
                    modifier = Modifier.rowBleed(),
                    onChecked = { readOnly = it },
                )
            }
        },
        dismissButton = { ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
        confirmButton = {
            ActionTextButton(onClick = { onAdd(DirectoryBind(host.trim(), guest.trim(), readOnly)) }, enabled = valid) {
                Text(stringResource(R.string.add))
            }
        },
    )
}
