package dev.zerotermux.access.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.access.AccessLevel
import dev.zerotermux.access.AccessPermission
import dev.zerotermux.access.AccessScope
import dev.zerotermux.access.AccessTemplate
import dev.zerotermux.access.AccessZone
import dev.zerotermux.access.BuiltInAccessTemplate
import dev.zerotermux.access.TemplateUser
import dev.zerotermux.access.UserAccessTemplate
import dev.zerotermux.common.AppDialog
import dev.zerotermux.common.FullAccessMark
import dev.zerotermux.common.FullAccessRiskDialog
import dev.zerotermux.common.ActionIconButton
import dev.zerotermux.common.rowBleed
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.AppActionRow
import dev.zerotermux.common.AppActionRow
import dev.zerotermux.common.AppIcon
import dev.zerotermux.common.INLINE_ICON_SIZE
import dev.zerotermux.common.TRAILING_ICON_SIZE
import dev.zerotermux.common.AppInfoRow
import dev.zerotermux.common.CenteredList
import dev.zerotermux.common.ChoiceRow
import dev.zerotermux.common.FieldLabel
import dev.zerotermux.common.RowGroup
import dev.zerotermux.common.SectionHeading
import dev.zerotermux.common.StoredDataUnreadableNotice
import dev.zerotermux.common.facts
import dev.zerotermux.common.keepTogether
import dev.zerotermux.common.pluralStringResource
import dev.zerotermux.common.stringResource

/** The name people see for [this]: a built-in's resource, or the name the person gave it. */
@Composable
internal fun AccessTemplate.displayName(): String = when (this) {
    BuiltInAccessTemplate.ReadOnly -> stringResource(R.string.access_template_read_only)
    BuiltInAccessTemplate.Everyday -> stringResource(R.string.access_template_everyday)
    BuiltInAccessTemplate.FullAccess -> stringResource(R.string.access_full_access)
    is UserAccessTemplate -> name
    else -> id
}

/** One line on what [permission] lets a client do, for lists. */
@Composable
internal fun accessSummary(permission: AccessPermission): String =
    if (permission.fullAccess) {
        stringResource(R.string.access_full_access_summary)
    } else {
        val usable = permission.zones.count { it.value >= AccessLevel.Operate }
        val viewable = permission.zones.count { it.value == AccessLevel.ReadOnly }
        facts(
            if (usable > 0) pluralStringResource(R.plurals.access_summary_usable, usable, usable) else null,
            if (viewable > 0) pluralStringResource(R.plurals.access_summary_viewable, viewable, viewable) else null,
            stringResource(permission.effectiveApproval.label),
        )
    }

/**
 * A template or service name; full access carries the warning icon right after it, so the
 * name lines up with every other row while the risk stays visible.
 */
/**
 * The warning icon a full-access template carries wherever it is offered as a choice, so the
 * option reads as dangerous before it is picked; null for every other template.
 */
internal fun fullAccessMark(template: AccessTemplate): (@Composable () -> Unit)? =
    if (!template.permission.fullAccess) null else {
        { FullAccessMark() }
    }

@Composable
internal fun AccessName(name: String, fullAccess: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(name)
        if (fullAccess) {
            FullAccessMark(Modifier.size(INLINE_ICON_SIZE))
        }
    }
}

/**
 * The template manager: the three built-ins, then the person's own templates. A damaged store
 * says so and offers to clear it, since nothing can be saved over unreadable data.
 */
@Composable
internal fun AccessTemplatesPage(
    templates: List<AccessTemplate>,
    damaged: Boolean,
    onClearDamaged: () -> Unit,
    onOpen: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var confirmClear by rememberSaveable { mutableStateOf(false) }
    CenteredList(modifier) {
        if (damaged) {
            item(key = "damaged") {
                Column(Modifier.animateItem()) {
                    StoredDataUnreadableNotice(
                        title = stringResource(R.string.access_templates_unreadable_title),
                        body = stringResource(R.string.access_templates_unreadable_body),
                        onReport = null,
                    )
                    ActionTextButton(onClick = { confirmClear = true }) {
                        Text(stringResource(R.string.access_templates_clear))
                    }
                }
            }
        }
        listOf(true, false).forEach { builtIn ->
            val group = templates.filter { (it is BuiltInAccessTemplate) == builtIn }
            if (group.isNotEmpty()) item(key = "group-$builtIn") {
                RowGroup(
                    title = stringResource(if (builtIn) R.string.access_templates_builtin else R.string.access_templates_mine),
                    modifier = Modifier.animateItem(),
                ) {
                    group.forEach { template -> TemplateRow(template) { onOpen(template.id) } }
                }
            }
        }
    }
    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text(stringResource(R.string.access_templates_clear_title)) },
            text = { Text(stringResource(R.string.access_templates_clear_confirm)) },
            confirmButton = {
                ActionTextButton(onClick = { confirmClear = false; onClearDamaged() }) {
                    Text(stringResource(R.string.access_templates_clear))
                }
            },
            dismissButton = { ActionTextButton(onClick = { confirmClear = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun TemplateRow(template: AccessTemplate, onClick: () -> Unit) {
    AppActionRow(
        label = template.displayName(),
        onClick = onClick,
        supporting = accessSummary(template.permission),
        trailing = { AppIcon(R.drawable.ic_chevron, modifier = Modifier.size(TRAILING_ICON_SIZE)) },
        headlineContent = { AccessName(template.displayName(), template.permission.fullAccess) },
    )
}

/**
 * One template: its name, the permission editor (read-only for built-ins), copying, and
 * deleting. A template a service still follows cannot be deleted; the dialog names who uses it.
 */
@Composable
internal fun AccessTemplateDetailPage(
    template: AccessTemplate,
    users: List<TemplateUser>,
    environments: List<AccessObject<Long>>,
    sshHosts: List<AccessObject<String>>,
    onRename: (String) -> Unit,
    onChange: (AccessPermission) -> Unit,
    onDuplicate: (String) -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val builtIn = template is BuiltInAccessTemplate
    val name = template.displayName()
    var renaming by rememberSaveable { mutableStateOf(false) }
    var duplicating by rememberSaveable { mutableStateOf(false) }
    var deleting by rememberSaveable { mutableStateOf(false) }
    CenteredList(modifier) {
        item(key = "identity") {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    SectionHeading(name, style = MaterialTheme.typography.headlineSmall)
                    if (!builtIn) {
                        Text(
                            stringResource(R.string.access_template_mine_note),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (!builtIn) {
                    ActionIconButton(onClick = { renaming = true }) {
                        AppIcon(R.drawable.ic_edit, description = stringResource(R.string.rename))
                    }
                }
            }
        }
        // 内置模板只提供只读摘要与复制为新模板；用户自己的模板保留完整编辑器与删除操作。
        if (builtIn) {
            item(key = "duplicate") {
                AppActionRow(stringResource(R.string.access_template_duplicate), onClick = { duplicating = true }, icon = R.drawable.ic_copy)
            }
            accessPermissionSummaryItems(template.permission)
        } else {
            accessPermissionItems(template.permission, environments, sshHosts, enabled = true, onChange = onChange)
            item(key = "actions") {
                Column(Modifier.padding(top = 8.dp)) {
                    AppActionRow(stringResource(R.string.access_template_duplicate), onClick = { duplicating = true }, icon = R.drawable.ic_copy)
                    AppActionRow(
                        stringResource(R.string.access_template_delete),
                        onClick = { deleting = true },
                        icon = R.drawable.ic_delete,
                        destructive = true,
                    )
                }
            }
        }
    }
    if (renaming) {
        TemplateNameDialog(
            title = stringResource(R.string.rename),
            initial = name,
            confirm = stringResource(R.string.save),
            onConfirm = { renaming = false; onRename(it) },
            onDismiss = { renaming = false },
        )
    }
    if (duplicating) {
        TemplateNameDialog(
            title = stringResource(R.string.access_template_duplicate),
            initial = stringResource(R.string.access_template_copy_name, name),
            confirm = stringResource(R.string.access_template_create),
            onConfirm = { duplicating = false; onDuplicate(it) },
            onDismiss = { duplicating = false },
        )
    }
    if (deleting) {
        if (users.isEmpty()) {
            AlertDialog(
                onDismissRequest = { deleting = false },
                title = { Text(stringResource(R.string.access_template_delete_title, keepTogether(name))) },
                text = { Text(stringResource(R.string.access_template_delete_confirm, name)) },
                confirmButton = {
                    ActionTextButton(
                        onClick = { deleting = false; onDelete() },
                        contentColor = MaterialTheme.colorScheme.error,
                    ) {
                        Text(stringResource(R.string.delete))
                    }
                },
                dismissButton = { ActionTextButton(onClick = { deleting = false }) { Text(stringResource(R.string.cancel)) } },
            )
        } else {
            // Deleting it would leave these clients with no permission at all; they move first.
            AlertDialog(
                onDismissRequest = { deleting = false },
                title = { Text(stringResource(R.string.access_template_in_use_title)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.access_template_in_use_body))
                        users.forEach { user ->
                            Text(
                                when (user) {
                                    is TemplateUser.McpService -> user.name
                                    TemplateUser.RemoteAccess -> stringResource(R.string.remote_access)
                                },
                                style = MaterialTheme.typography.bodyLarge,
                            )
                        }
                    }
                },
                confirmButton = { ActionTextButton(onClick = { deleting = false }) { Text(stringResource(R.string.close)) } },
            )
        }
    }
}

/**
 * The dialog that starts a template: a name and the template to copy from. Built-ins come
 * first; the copy then opens for editing.
 */
@Composable
internal fun NewAccessTemplateDialog(
    templates: List<AccessTemplate>,
    onCreate: (name: String, fromId: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by rememberSaveable { mutableStateOf("") }
    var from by rememberSaveable { mutableStateOf(BuiltInAccessTemplate.Everyday.id) }
    // Starting from a full-access template grants full access, so it asks like the switch does.
    var confirmFull by rememberSaveable { mutableStateOf<String?>(null) }
    confirmFull?.let { id ->
        FullAccessRiskDialog(onConfirm = { from = id; confirmFull = null }, onDismiss = { confirmFull = null })
    }
    AppDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.access_template_new)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.access_template_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                FieldLabel(stringResource(R.string.access_template_based_on))
                Column(Modifier.rowBleed().selectableGroup()) {
                    templates.forEach { template ->
                        ChoiceRow(
                            label = template.displayName(),
                            selected = from == template.id,
                            onClick = { if (template.permission.fullAccess) confirmFull = template.id else from = template.id },
                            trailingContent = fullAccessMark(template),
                        )
                    }
                }
            }
        },
        confirmButton = {
            ActionTextButton(onClick = { onCreate(name.trim(), from) }, enabled = name.isNotBlank()) {
                Text(stringResource(R.string.access_template_create))
            }
        },
        dismissButton = { ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun TemplateNameDialog(
    title: String,
    initial: String,
    confirm: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by rememberSaveable { mutableStateOf(initial) }
    AppDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(R.string.access_template_name)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            ActionTextButton(onClick = { onConfirm(name.trim()) }, enabled = name.isNotBlank()) { Text(confirm) }
        },
        dismissButton = { ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/**
 * 内置权限模板的只读摘要：完全访问行（启用时）、各功能区级别与作用范围，以及命令执行前确认方式。
 */
private fun LazyListScope.accessPermissionSummaryItems(permission: AccessPermission) {
    if (permission.fullAccess) {
        item(key = "summary-full-access") {
            AppInfoRow(
                label = stringResource(R.string.access_full_access),
                supporting = stringResource(R.string.access_full_access_summary),
                leading = { FullAccessMark(contentDescription = null) },
            )
        }
    }
    AccessZone.entries.forEach { zone ->
        item(key = "summary-zone-${zone.name}") {
            val level = permission.level(zone)
            val levelText = stringResource(level.label)
            val scopeText = if (level == AccessLevel.Unavailable) {
                null
            } else {
                when (zone) {
                    AccessZone.Environments -> scopeSummaryText(
                        if (permission.fullAccess) AccessScope.All else permission.environments,
                    )
                    AccessZone.Ssh -> scopeSummaryText(
                        if (permission.fullAccess) AccessScope.All else permission.sshHosts,
                    )
                    else -> null
                }
            }
            AppInfoRow(
                label = stringResource(zone.label),
                value = facts(levelText, scopeText),
            )
        }
    }
    item(key = "summary-approval") {
        AppInfoRow(
            label = stringResource(R.string.access_approval),
            value = stringResource(permission.effectiveApproval.label),
        )
    }
}

@Composable
private fun scopeSummaryText(scope: AccessScope<*>): String = when (scope) {
    AccessScope.All -> stringResource(R.string.filter_all)
    is AccessScope.Selected -> pluralStringResource(R.plurals.selection_count, scope.ids.size, scope.ids.size)
}
