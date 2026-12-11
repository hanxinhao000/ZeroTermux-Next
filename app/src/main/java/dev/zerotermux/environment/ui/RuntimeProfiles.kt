package dev.zerotermux.environment.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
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
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.zerotermux.R
import dev.zerotermux.common.ActionIconButton
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.AppActionRow
import dev.zerotermux.common.AppIcon
import dev.zerotermux.common.AppTopBar
import dev.zerotermux.common.CenteredList
import dev.zerotermux.common.ChoiceRow
import dev.zerotermux.common.HomeGroupHeading
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import dev.zerotermux.common.actionCheckbox
import dev.zerotermux.common.facts
import dev.zerotermux.common.SwitchRow
import dev.zerotermux.common.keepTogether
import dev.zerotermux.common.pluralStringResource
import dev.zerotermux.common.stringResource
import dev.zerotermux.environment.DirectoryBind
import dev.zerotermux.environment.ROOTFS_RUNTIMES
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.RuntimeProfileActions
import dev.zerotermux.environment.defaultProfileId
import dev.zerotermux.environment.isValidBindGuest
import dev.zerotermux.environment.parseDnsServers

@Composable
internal fun profileName(profile: RuntimeProfile): String =
    profile.name ?: stringResource(R.string.runtime_profile_default)

/**
 * The "Configuration" row of an environment, when creating it and on its details page: shows the
 * profile in use and opens a picker of the runtime's profiles, where one can also be created or
 * edited on the spot without going to Settings.
 */
@Composable
internal fun RuntimeProfileField(
    runtime: RuntimeKind,
    selectedId: String?,
    profiles: List<RuntimeProfile>,
    /** How many environments use each profile id; defaults count environments without a profile. */
    usage: Map<String, Int>,
    actions: RuntimeProfileActions,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    /** An icon for rows that sit among other icon rows, such as the details page's manage group. */
    icon: Int? = null,
) {
    val options = profiles.filter { it.runtime == runtime }
    val selected = options.firstOrNull { it.id == selectedId } ?: options.firstOrNull { it.builtIn } ?: return
    var picking by rememberSaveable { mutableStateOf(false) }
    var editing by rememberSaveable { mutableStateOf<RuntimeProfile?>(null) }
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
                Column(Modifier.verticalScroll(rememberScrollState()).selectableGroup()) {
                    options.forEach { profile ->
                        ChoiceRow(
                            label = profileName(profile),
                            selected = profile.id == selected.id,
                            onClick = {
                                onSelect(profile.id)
                                picking = false
                            },
                            supporting = usageText(usage[profile.id] ?: 0),
                            trailingContent = {
                                ActionIconButton(onClick = { editing = profile }) {
                                    AppIcon(
                                        R.drawable.ic_edit,
                                        description = stringResource(R.string.runtime_profile_edit_named, profileName(profile)),
                                    )
                                }
                            },
                        )
                    }
                    AppActionRow(
                        stringResource(R.string.runtime_profile_new),
                        onClick = { editing = RuntimeProfile(actions.newId(), runtime, name = "") },
                        icon = R.drawable.ic_add,
                    )
                }
            },
            confirmButton = {
                ActionTextButton(onClick = { picking = false }) { Text(stringResource(R.string.close)) }
            },
        )
    }
    editing?.let { profile ->
        val isNew = options.none { it.id == profile.id }
        RuntimeProfileEditor(
            initial = profile,
            isNew = isNew,
            usedBy = usage[profile.id] ?: 0,
            onSave = {
                actions.save(it)
                // A configuration made from here is the one the person wants for this environment.
                if (isNew) {
                    onSelect(it.id)
                    picking = false
                }
                editing = null
            },
            onCopy = { editing = it.copy(id = actions.newId()) },
            onDelete = {
                actions.delete(profile.id)
                if (profile.id == selected.id) onSelect(defaultProfileId(runtime))
                editing = null
            },
            onDismiss = { editing = null },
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
    modifier: Modifier = Modifier,
) {
    var editing by rememberSaveable { mutableStateOf<RuntimeProfile?>(null) }
    CenteredList(modifier) {
        ROOTFS_RUNTIMES.forEach { runtime ->
            item(key = runtime.name) {
                Column {
                    HomeGroupHeading(stringResource(runtime.label))
                    profiles.filter { it.runtime == runtime }.forEach { profile ->
                        AppActionRow(
                            profileName(profile),
                            onClick = { editing = profile },
                            supporting = usageText(usage[profile.id] ?: 0),
                        )
                    }
                    AppActionRow(
                        stringResource(R.string.runtime_profile_new),
                        onClick = { editing = RuntimeProfile(actions.newId(), runtime, name = "") },
                        icon = R.drawable.ic_add,
                    )
                }
            }
        }
    }
    editing?.let { profile ->
        RuntimeProfileEditor(
            initial = profile,
            isNew = profiles.none { it.id == profile.id },
            usedBy = usage[profile.id] ?: 0,
            onSave = {
                actions.save(it)
                editing = null
            },
            onCopy = { editing = it.copy(id = actions.newId()) },
            onDelete = {
                actions.delete(profile.id)
                editing = null
            },
            onDismiss = { editing = null },
        )
    }
}

/**
 * Edits one profile on a full screen of its own, since a chroot profile has many settings. Only
 * the settings its runtime uses are shown. Saving is explicit; closing discards the changes.
 */
@Composable
private fun RuntimeProfileEditor(
    initial: RuntimeProfile,
    isNew: Boolean,
    usedBy: Int,
    onSave: (RuntimeProfile) -> Unit,
    /** Starts a new profile from the current settings, for one environment that needs its own; the caller gives it an id. */
    onCopy: (RuntimeProfile) -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    var draft by rememberSaveable(initial.id) { mutableStateOf(initial) }
    var dnsText by rememberSaveable(initial.id) { mutableStateOf(initial.dns.joinToString(", ")) }
    var memoryText by rememberSaveable(initial.id) { mutableStateOf(initial.memoryLimitMb?.toString().orEmpty()) }
    var cpuText by rememberSaveable(initial.id) { mutableStateOf(initial.cpuLimitPercent?.toString().orEmpty()) }
    var addingBind by rememberSaveable { mutableStateOf(false) }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    val memory = memoryText.trim().takeIf { it.isNotEmpty() }?.toIntOrNull()
    val cpu = cpuText.trim().takeIf { it.isNotEmpty() }?.toIntOrNull()
    val numbersValid = (memoryText.isBlank() || (memory != null && memory > 0)) &&
        (cpuText.isBlank() || (cpu != null && cpu in 1..100))
    // Null while the text holds an entry that is not an IP address; saving is
    // refused rather than writing a resolv.conf the resolver cannot use.
    val dnsServers = parseDnsServers(dnsText)
    val canSave = (initial.builtIn || !draft.name.isNullOrBlank()) && numbersValid && dnsServers != null
    fun result() = draft.copy(
        name = if (initial.builtIn) null else draft.name?.trim(),
        dns = dnsServers.orEmpty(),
        memoryLimitMb = memory,
        cpuLimitPercent = cpu,
        // The engine sets a host name only inside its own namespace, so it is dropped without one.
        hostname = draft.hostname?.trim()?.takeIf { it.isNotEmpty() && draft.isolate },
    )
    val chroot = initial.runtime == RuntimeKind.Chroot
    val copyName = stringResource(
        R.string.runtime_profile_copy_name,
        draft.name?.takeIf { it.isNotBlank() } ?: stringResource(R.string.runtime_profile_default),
    )

    Dialog(
        onDismissRequest = onDismiss,
        // Edge to edge like the pages it opens from; the Scaffold keeps content clear of the system bars.
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Scaffold(
            topBar = {
                AppTopBar(
                    title = stringResource(if (isNew) R.string.runtime_profile_new else R.string.runtime_profile_edit),
                    navigationIcon = {
                        ActionIconButton(onClick = onDismiss) {
                            AppIcon(R.drawable.ic_close, description = stringResource(R.string.cancel))
                        }
                    },
                    actions = {
                        ActionTextButton(onClick = { onSave(result()) }, enabled = canSave) {
                            Text(stringResource(R.string.save))
                        }
                    },
                )
            },
        ) { padding ->
            CenteredList(Modifier.fillMaxSize().padding(padding)) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(initial.runtime.label), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (initial.builtIn) {
                            Text(stringResource(R.string.runtime_profile_default), style = MaterialTheme.typography.headlineSmall)
                        } else {
                            OutlinedTextField(
                                value = draft.name.orEmpty(),
                                onValueChange = { draft = draft.copy(name = it) },
                                modifier = Modifier.fillMaxWidth(),
                                label = { Text(stringResource(R.string.runtime_profile_name)) },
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
                item {
                    Column {
                        SwitchRow(
                            label = stringResource(R.string.profile_storage),
                            supporting = stringResource(R.string.profile_storage_body),
                            checked = draft.sharedStorage,
                            onChecked = { draft = draft.copy(sharedStorage = it) },
                        )
                        if (initial.runtime == RuntimeKind.PRoot) {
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
                item {
                    Column {
                        HomeGroupHeading(stringResource(R.string.profile_binds))
                        draft.binds.forEach { bind ->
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
                        AppActionRow(stringResource(R.string.profile_bind_add), onClick = { addingBind = true }, icon = R.drawable.ic_add)
                    }
                }
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedTextField(
                            value = dnsText,
                            onValueChange = { dnsText = it },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text(stringResource(R.string.profile_dns)) },
                            placeholder = { Text(stringResource(R.string.profile_dns_hint)) },
                            isError = dnsText.isNotBlank() && dnsServers == null,
                            supportingText = {
                                if (dnsText.isNotBlank() && dnsServers == null) {
                                    Text(stringResource(R.string.profile_dns_invalid))
                                }
                            },
                            singleLine = true,
                        )
                        AnimatedVisibility(
                            visible = chroot,
                            enter = fadeIn(tween(SHORT_UI_TRANSITION_MS)) + expandVertically(tween(SHORT_UI_TRANSITION_MS)),
                            exit = fadeOut(tween(SHORT_UI_TRANSITION_MS)) + shrinkVertically(tween(SHORT_UI_TRANSITION_MS)),
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                NumberField(memoryText, { memoryText = it }, R.string.profile_memory)
                                NumberField(cpuText, { cpuText = it }, R.string.profile_cpu)
                                // A host name only exists inside separate namespaces, so the field follows that switch.
                                AnimatedVisibility(
                                    visible = draft.isolate,
                                    enter = fadeIn(tween(SHORT_UI_TRANSITION_MS)) + expandVertically(tween(SHORT_UI_TRANSITION_MS)),
                                    exit = fadeOut(tween(SHORT_UI_TRANSITION_MS)) + shrinkVertically(tween(SHORT_UI_TRANSITION_MS)),
                                ) {
                                    OutlinedTextField(
                                        value = draft.hostname.orEmpty(),
                                        onValueChange = { draft = draft.copy(hostname = it) },
                                        modifier = Modifier.fillMaxWidth(),
                                        label = { Text(stringResource(R.string.profile_hostname)) },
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
                                onClick = { onCopy(result().copy(name = copyName)) },
                                icon = R.drawable.ic_add,
                            )
                            if (!initial.builtIn) {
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
        }
    }

    if (addingBind) {
        BindDialog(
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
            title = { Text(stringResource(R.string.runtime_profile_delete_confirm, keepTogether(profileName(initial)))) },
            text = { Text(stringResource(R.string.runtime_profile_delete_body)) },
            dismissButton = { ActionTextButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.cancel)) } },
            confirmButton = {
                ActionTextButton(onClick = onDelete, contentColor = MaterialTheme.colorScheme.error) {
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
        placeholder = { Text(stringResource(R.string.profile_no_limit)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        singleLine = true,
    )
}

@Composable
private fun BindDialog(onDismiss: () -> Unit, onAdd: (DirectoryBind) -> Unit) {
    var host by rememberSaveable { mutableStateOf("") }
    var guest by rememberSaveable { mutableStateOf("") }
    var readOnly by rememberSaveable { mutableStateOf(false) }
    // Both are absolute paths; the guest one additionally cannot be the
    // container's root — ruri rejects "/" at launch and mounting over it would
    // hide the whole rootfs anyway.
    val guestValid = isValidBindGuest(guest.trim())
    val valid = host.trim().startsWith("/") && guestValid
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.profile_bind_add)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = host,
                    onValueChange = { host = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.profile_bind_host)) },
                    placeholder = { Text("/sdcard/Projects") },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = guest,
                    onValueChange = { guest = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.profile_bind_guest)) },
                    placeholder = { Text("/root/projects") },
                    isError = guest.isNotBlank() && !guestValid,
                    supportingText = {
                        if (guest.isNotBlank() && !guestValid) {
                            Text(stringResource(R.string.profile_bind_guest_invalid))
                        }
                    },
                    singleLine = true,
                )
                Row(
                    Modifier.fillMaxWidth().actionCheckbox(readOnly) { readOnly = !readOnly },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = readOnly, onCheckedChange = null)
                    Text(stringResource(R.string.profile_bind_read_only), Modifier.padding(start = 8.dp))
                }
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
