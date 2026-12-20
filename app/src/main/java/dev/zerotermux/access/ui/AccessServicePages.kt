package dev.zerotermux.access.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.animation.AnimatedContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.access.AccessPermission
import dev.zerotermux.access.BuiltInAccessTemplate
import dev.zerotermux.access.AccessTemplate
import dev.zerotermux.access.AccessTokenStatus
import dev.zerotermux.access.CertificateExpiry
import dev.zerotermux.access.McpService
import dev.zerotermux.access.McpSettings
import dev.zerotermux.access.PairedBrowser
import dev.zerotermux.access.PairingCode
import dev.zerotermux.access.RemoteAccessConfig
import dev.zerotermux.access.ServicePermission
import dev.zerotermux.access.resolve
import dev.zerotermux.common.AppDialog
import dev.zerotermux.common.FullAccessMark
import dev.zerotermux.common.FullAccessRiskDialog
import dev.zerotermux.common.ActionIconButton
import dev.zerotermux.common.rowBleed
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.AppActionRow
import dev.zerotermux.common.AppIcon
import dev.zerotermux.common.CenteredList
import dev.zerotermux.common.ChoiceRow
import dev.zerotermux.common.EmptyState
import dev.zerotermux.common.FieldLabel
import dev.zerotermux.common.HomeGroupHeading
import dev.zerotermux.common.Reveal
import dev.zerotermux.common.RowGroup
import dev.zerotermux.common.StateSwap
import dev.zerotermux.common.SectionHeading
import dev.zerotermux.common.StoredDataUnreadableNotice
import dev.zerotermux.common.SwitchRow
import dev.zerotermux.common.facts
import dev.zerotermux.common.keepTogether
import dev.zerotermux.common.rememberCopyConfirmation
import dev.zerotermux.common.stringResource
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.runtime.key
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import kotlinx.coroutines.delay
import java.text.DateFormat
import java.util.Date
import androidx.compose.material3.LocalTextStyle
import androidx.compose.ui.platform.LocalDensity

/**
 * Stored settings that no longer read: nothing can be saved over them, so the page says so and
 * offers to start over, after asking.
 */
@Composable
private fun DamagedNotice(title: Int, body: Int, onClear: () -> Unit) {
    var confirming by rememberSaveable { mutableStateOf(false) }
    Column {
        StoredDataUnreadableNotice(title = stringResource(title), body = stringResource(body), onReport = null)
        ActionTextButton(onClick = { confirming = true }) { Text(stringResource(R.string.access_settings_clear)) }
    }
    if (confirming) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text(stringResource(R.string.access_settings_clear_title)) },
            text = { Text(stringResource(R.string.access_settings_clear_confirm)) },
            confirmButton = {
                ActionTextButton(onClick = { confirming = false; onClear() }) { Text(stringResource(R.string.access_settings_clear)) }
            },
            dismissButton = { ActionTextButton(onClick = { confirming = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

/** What a service's permission is called in a row: the template's name, or "Based on x, modified". */
@Composable
internal fun servicePermissionLabel(permission: ServicePermission, templates: List<AccessTemplate>): String =
    when (permission) {
        is ServicePermission.TemplateRef -> templates.firstOrNull { it.id == permission.templateId }?.displayName()
            ?: stringResource(R.string.access_template_missing)
        is ServicePermission.Custom -> {
            val base = permission.basedOnTemplateId?.let { id -> templates.firstOrNull { it.id == id }?.displayName() }
                ?: permission.basedOnName
            if (base != null) stringResource(R.string.access_based_on, base) else stringResource(R.string.access_custom)
        }
    }

/**
 * The MCP page: the master switch, how clients reach a service, and the services. A service
 * opens its own page; [onAdd] starts a new one from the top bar.
 */
@Composable
internal fun McpPage(
    settings: McpSettings,
    services: List<McpService>,
    templates: List<AccessTemplate>,
    damaged: Boolean,
    onClearDamaged: () -> Unit,
    onEnabled: (Boolean) -> Unit,
    onOpen: (McpService) -> Unit,
    /** Why the enabled service is not running, worded for this page; null when it runs or is off. */
    problem: String?,
    modifier: Modifier = Modifier,
) {
    CenteredList(modifier) {
        if (damaged) {
            item(key = "damaged") {
                DamagedNotice(R.string.mcp_unreadable_title, R.string.mcp_unreadable_body, onClearDamaged)
            }
        }
        item(key = "enabled") {
            RowGroup(title = null) {
                SwitchRow(
                    label = stringResource(R.string.mcp_enable),
                    supporting = stringResource(R.string.mcp_enable_note, settings.port),
                    checked = settings.enabled,
                    onChecked = onEnabled,
                )
            }
        }
        item(key = "problem") {
            var lastProblem by remember { mutableStateOf(problem) }
            if (problem != null) lastProblem = problem
            Reveal(visible = problem != null) {
                lastProblem?.let { ProblemLine(it) }
            }
        }
        if (services.isEmpty()) {
            item(key = "services-heading") {
                Box(Modifier.animateItem()) { HomeGroupHeading(stringResource(R.string.mcp_services)) }
            }
            item(key = "empty") {
                Box(Modifier.animateItem().padding(vertical = 24.dp, horizontal = 16.dp)) {
                    EmptyState(
                        icon = R.drawable.ic_server,
                        title = stringResource(R.string.mcp_services_empty_title),
                        body = stringResource(R.string.mcp_services_empty_body),
                    )
                }
            }
        } else {
            item(key = "services") {
                RowGroup(
                    stringResource(R.string.mcp_services),
                    modifier = Modifier.animateItem().animateContentSize(tween(SHORT_UI_TRANSITION_MS)),
                ) {
                    services.forEach { service ->
                        key(service.id) {
                            val permission = service.permission.resolve(templates)
                            AppActionRow(
                                label = service.name,
                                onClick = { onOpen(service) },
                                supportingContent = {
                                    ServicePermissionLine(
                                        label = if (service.disabled) {
                                            facts(servicePermissionLabel(service.permission, templates), stringResource(R.string.mcp_service_disabled))
                                        } else {
                                            servicePermissionLabel(service.permission, templates)
                                        },
                                        fullAccess = permission?.fullAccess == true,
                                    )
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

/** A permission's name under a service, led by the warning icon when it grants full access. */
@Composable
private fun ServicePermissionLine(label: String, fullAccess: Boolean) {
    // The icon is one text line tall: at its default 24 dp it made this line taller than a
    // plain supporting line, opening a wider gap under the row's label than other rows have.
    val lineHeight = with(LocalDensity.current) { LocalTextStyle.current.lineHeight.toDp() }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (fullAccess) {
            FullAccessMark(Modifier.padding(end = 2.dp).size(lineHeight))
        }
        Text(label, color = if (fullAccess) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/**
 * One MCP service: name, access token, permission, switching it off, and deleting it. The
 * token never shows by itself: [onRevealToken] reads it when the person asks, and regenerating
 * asks first, because every client using the old one stops working.
 */
@Composable
internal fun McpServicePage(
    service: McpService,
    templates: List<AccessTemplate>,
    /** The service's full addresses (`http://IP:port/mcp/segment`) while the server runs. */
    addresses: List<String>,
    tokenStatus: AccessTokenStatus,
    onRename: (String) -> Unit,
    onRevealToken: () -> String?,
    onRegenerateToken: () -> String?,
    onPermission: () -> Unit,
    onDisabled: (Boolean) -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var renaming by rememberSaveable { mutableStateOf(false) }
    var regenerating by rememberSaveable { mutableStateOf(false) }
    var deleting by rememberSaveable { mutableStateOf(false) }
    var shownToken by rememberSaveable { mutableStateOf<String?>(null) }
    val permission = service.permission.resolve(templates)
    CenteredList(modifier) {
        item(key = "identity") {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                SectionHeading(service.name, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
                ActionIconButton(onClick = { renaming = true }) {
                    AppIcon(R.drawable.ic_edit, description = stringResource(R.string.rename))
                }
            }
        }
        if (addresses.isNotEmpty()) {
            item(key = "addresses") { AddressRows(addresses) }
        }
        item(key = "settings") {
            RowGroup(title = null) {
                AppActionRow(
                    label = stringResource(R.string.mcp_token),
                    onClick = { shownToken = onRevealToken() },
                    value = when (tokenStatus) {
                        AccessTokenStatus.Set -> stringResource(R.string.mcp_token_show)
                        AccessTokenStatus.None, AccessTokenStatus.Unreadable -> null
                    },
                    supporting = when (tokenStatus) {
                        AccessTokenStatus.Set -> "••••••••••••"
                        AccessTokenStatus.None -> stringResource(R.string.mcp_token_none)
                        AccessTokenStatus.Unreadable -> stringResource(R.string.mcp_token_unreadable)
                    },
                )
                AppActionRow(
                    label = stringResource(if (tokenStatus == AccessTokenStatus.Set) R.string.mcp_token_regenerate else R.string.mcp_token_generate),
                    onClick = {
                        if (tokenStatus == AccessTokenStatus.Set) regenerating = true else shownToken = onRegenerateToken()
                    },
                    icon = R.drawable.ic_key,
                )
                AppActionRow(
                    label = stringResource(R.string.access_permission),
                    onClick = onPermission,
                    supportingContent = {
                        ServicePermissionLine(servicePermissionLabel(service.permission, templates), permission?.fullAccess == true)
                    },
                )
                SwitchRow(
                    label = stringResource(R.string.mcp_service_on),
                    supporting = stringResource(R.string.mcp_service_on_note),
                    checked = !service.disabled,
                    onChecked = { onDisabled(!it) },
                )
                AppActionRow(
                    stringResource(R.string.mcp_service_delete),
                    onClick = { deleting = true },
                    icon = R.drawable.ic_delete,
                    destructive = true,
                )
            }
        }
    }
    if (renaming) {
        ServiceNameDialog(
            title = stringResource(R.string.rename),
            initial = service.name,
            confirm = stringResource(R.string.save),
            onConfirm = { renaming = false; onRename(it) },
            onDismiss = { renaming = false },
        )
    }
    if (regenerating) {
        AlertDialog(
            onDismissRequest = { regenerating = false },
            title = { Text(stringResource(R.string.mcp_token_regenerate)) },
            text = { Text(stringResource(R.string.mcp_token_regenerate_body)) },
            confirmButton = {
                ActionTextButton(onClick = { regenerating = false; shownToken = onRegenerateToken() }) {
                    Text(stringResource(R.string.mcp_token_regenerate_confirm))
                }
            },
            dismissButton = { ActionTextButton(onClick = { regenerating = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    shownToken?.let { token -> TokenDialog(token, onDismiss = { shownToken = null }) }
    if (deleting) {
        AlertDialog(
            onDismissRequest = { deleting = false },
            title = { Text(stringResource(R.string.mcp_service_delete_title, keepTogether(service.name))) },
            text = { Text(stringResource(R.string.mcp_service_delete_confirm, service.name)) },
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
    }
}

/** The token in full, once, with copying; it is not kept on the page after the dialog closes. */
@Composable
private fun TokenDialog(token: String, onDismiss: () -> Unit) {
    val clipboard = rememberCopyConfirmation(LocalContext.current)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.mcp_token)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(token, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
                Text(
                    stringResource(R.string.mcp_token_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            ActionTextButton(onClick = { clipboard.copy(TOKEN_CLIP_LABEL, token, item = "token") }) {
                Text(stringResource(if (clipboard.copied == "token") R.string.copied else R.string.copy))
            }
        },
        dismissButton = { ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) } },
    )
}

/** The clipboard label of a copied token; systems that show clip labels show this. */
private const val TOKEN_CLIP_LABEL = "MCP token"

/**
 * Starting a service: its name and the template it follows. Picking full access asks first,
 * like everywhere else a permission is chosen.
 */
@Composable
internal fun NewMcpServiceDialog(
    templates: List<AccessTemplate>,
    defaultTemplateId: String,
    onCreate: (name: String, templateId: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by rememberSaveable { mutableStateOf("") }
    var templateId by rememberSaveable { mutableStateOf(defaultTemplateId) }
    var riskFor by rememberSaveable { mutableStateOf<String?>(null) }
    AppDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.mcp_service_new)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.mcp_service_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                FieldLabel(stringResource(R.string.access_permission))
                Column(Modifier.rowBleed().selectableGroup()) {
                    templates.forEach { template ->
                        ChoiceRow(
                            label = template.displayName(),
                            selected = template.id == templateId,
                            onClick = {
                                if (template.permission.fullAccess && template.id != templateId) riskFor = template.id
                                else templateId = template.id
                            },
                            trailingContent = fullAccessMark(template),
                        )
                    }
                }
            }
        },
        confirmButton = {
            ActionTextButton(onClick = { onCreate(name.trim(), templateId) }, enabled = name.isNotBlank()) {
                Text(stringResource(R.string.mcp_service_create))
            }
        },
        dismissButton = { ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
    riskFor?.let { id ->
        FullAccessRiskDialog(onConfirm = { templateId = id; riskFor = null }, onDismiss = { riskFor = null })
    }
}

@Composable
private fun ServiceNameDialog(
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
                label = { Text(stringResource(R.string.mcp_service_name)) },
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
 * The permission an MCP service or the remote access follows: one of the templates, or a copy
 * of its own. Editing a template-following permission turns it into a copy "based on" that
 * template; the copy can be saved back as a new template.
 */
@Composable
internal fun ServicePermissionPage(
    permission: ServicePermission,
    templates: List<AccessTemplate>,
    environments: List<AccessObject<Long>>,
    sshHosts: List<AccessObject<String>>,
    onChange: (ServicePermission) -> Unit,
    onSaveAsTemplate: (name: String, AccessPermission) -> Unit,
    /** Opens a template's own page: the editor for one of the person's, the summary for a built-in one. */
    onOpenTemplate: (AccessTemplate) -> Unit,
    modifier: Modifier = Modifier,
) {
    var riskFor by rememberSaveable { mutableStateOf<String?>(null) }
    var savingAs by rememberSaveable { mutableStateOf(false) }
    val resolved = permission.resolve(templates)
    val custom = permission as? ServicePermission.Custom
    // Template names are read here, in composition, for the "based on" snapshot a click records.
    val templateNames = templates.associate { it.id to it.displayName() }
    CenteredList(modifier) {
        item(key = "templates") {
            RowGroup(stringResource(R.string.access_follow_template), modifier = Modifier.selectableGroup()) {
                templates.forEach { template ->
                    ChoiceRow(
                        label = template.displayName(),
                        selected = permission is ServicePermission.TemplateRef && permission.templateId == template.id,
                        onClick = {
                            if (template.permission.fullAccess) riskFor = template.id
                            else onChange(ServicePermission.TemplateRef(template.id))
                        },
                        // The template is edited where it is chosen, as a runtime configuration is.
                        trailingContent = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                fullAccessMark(template)?.invoke()
                                val builtIn = template is BuiltInAccessTemplate
                                ActionIconButton(onClick = { onOpenTemplate(template) }) {
                                    AppIcon(
                                        if (builtIn) R.drawable.ic_visibility else R.drawable.ic_edit,
                                        description = stringResource(
                                            if (builtIn) R.string.access_template_view_named else R.string.access_template_edit_named,
                                            template.displayName(),
                                        ),
                                    )
                                }
                            }
                        },
                    )
                }
                ChoiceRow(
                    label = custom?.let { servicePermissionLabel(it, templates) } ?: stringResource(R.string.access_custom),
                    selected = custom != null,
                    onClick = {
                        if (custom == null && resolved != null) {
                            val base = (permission as? ServicePermission.TemplateRef)?.templateId
                            onChange(
                                ServicePermission.Custom(
                                    resolved,
                                    basedOnTemplateId = base,
                                    basedOnName = base?.let(templateNames::get),
                                ),
                            )
                        }
                    },
                )
            }
        }
        item(key = "custom") {
            var lastCustom by remember { mutableStateOf(custom) }
            if (custom != null) lastCustom = custom
            Reveal(visible = custom != null) {
                val shown = custom ?: lastCustom
                if (shown != null) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        AccessPermissionSections(shown.permission, environments, sshHosts, enabled = true) { edited ->
                            onChange(shown.copy(permission = edited))
                        }
                        RowGroup(title = null) {
                            AppActionRow(
                                stringResource(R.string.access_save_as_template),
                                onClick = { savingAs = true },
                                icon = R.drawable.ic_copy,
                            )
                        }
                    }
                }
            }
        }
    }
    riskFor?.let { id ->
        FullAccessRiskDialog(
            onConfirm = { riskFor = null; onChange(ServicePermission.TemplateRef(id)) },
            onDismiss = { riskFor = null },
        )
    }
    if (savingAs && custom != null) {
        ServiceNameDialog(
            title = stringResource(R.string.access_save_as_template),
            initial = custom.basedOnName?.let { stringResource(R.string.access_template_copy_name, it) } ?: "",
            confirm = stringResource(R.string.access_template_create),
            onConfirm = { savingAs = false; onSaveAsTemplate(it, custom.permission) },
            onDismiss = { savingAs = false },
        )
    }
}

/**
 * The remote access page: the switch, the certificate the browsers trust, the permission, and
 * the browsers paired so far. The address and pairing come from the running server.
 */
@Composable
internal fun RemoteAccessPage(
    config: RemoteAccessConfig,
    templates: List<AccessTemplate>,
    now: Long,
    /** `https://IP:port` for each address the server is accepting on; empty while not running. */
    addresses: List<String>,
    /** Why the enabled service is not running, worded for this page; null when it runs or is off. */
    problem: String?,
    /** Issues a fresh pairing code; only offered while the server runs. */
    onStartPairing: () -> PairingCode,
    /** Retires the open code when the dialog closes without pairing. */
    onCancelPairing: () -> Unit,
    onEnabled: (Boolean) -> Unit,
    /**
     * Issues a new self-signed certificate. Offered always, because it is the only way out of
     * an expired certificate or one whose key the Keystore can no longer open.
     */
    onRegenerateCertificate: () -> Unit,
    onPermission: () -> Unit,
    onRemoveBrowser: (PairedBrowser) -> Unit,
    onRemoveAllBrowsers: () -> Unit,
    damaged: Boolean,
    onClearDamaged: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var removing by rememberSaveable { mutableStateOf<String?>(null) }
    var removingAll by rememberSaveable { mutableStateOf(false) }
    var regenerating by rememberSaveable { mutableStateOf(false) }
    // The code lives only in memory on the server, so it is not saved across recreation:
    // a restored dialog would show a code that no longer works.
    var pairing by remember { mutableStateOf<PairingCode?>(null) }
    var browsersAtPairing by remember { mutableIntStateOf(0) }
    val permission = config.permission.resolve(templates)
    // A browser that pairs adds itself to the list: that is the dialog's success, so it closes.
    LaunchedEffect(config.pairedBrowsers.size) {
        if (pairing != null && config.pairedBrowsers.size > browsersAtPairing) pairing = null
    }
    CenteredList(modifier) {
        if (damaged) {
            item(key = "damaged") {
                DamagedNotice(R.string.remote_access_unreadable_title, R.string.remote_access_unreadable_body, onClearDamaged)
            }
        }
        item(key = "enabled") {
            RowGroup(title = null) {
                SwitchRow(
                    label = stringResource(R.string.remote_access_enable),
                    supporting = stringResource(R.string.remote_access_enable_note, config.port),
                    checked = config.enabled,
                    onChecked = onEnabled,
                )
            }
        }
        item(key = "problem") {
            var lastProblem by remember { mutableStateOf(problem) }
            if (problem != null) lastProblem = problem
            Reveal(visible = problem != null) {
                lastProblem?.let { ProblemLine(it) }
            }
        }
        if (addresses.isNotEmpty()) {
            item(key = "addresses") { AddressRows(addresses) }
        }
        item(key = "certificate") {
            RowGroup(stringResource(R.string.remote_access_certificate)) {
                val metadata = config.certificate?.metadata
                if (metadata == null) {
                    Text(
                        stringResource(R.string.remote_access_certificate_pending),
                        modifier = Modifier.padding(16.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    val expiry = metadata.expiryState(now)
                    val until = DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(metadata.notAfter))
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(stringResource(R.string.remote_access_fingerprint), style = MaterialTheme.typography.bodyLarge)
                        Text(metadata.fingerprint, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                        Text(
                            when (expiry) {
                                CertificateExpiry.Valid -> stringResource(R.string.remote_access_certificate_valid_until, until)
                                CertificateExpiry.ExpiringSoon -> stringResource(R.string.remote_access_certificate_expiring, until)
                                CertificateExpiry.Expired -> stringResource(R.string.remote_access_certificate_expired, until)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (expiry == CertificateExpiry.Valid) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                        )
                    }
                }
                if (config.certificate != null) {
                    AppActionRow(
                        stringResource(R.string.remote_access_certificate_regenerate),
                        onClick = { regenerating = true },
                        icon = R.drawable.ic_shield,
                    )
                }
            }
        }
        item(key = "permission") {
            RowGroup(title = null) {
                AppActionRow(
                    label = stringResource(R.string.access_permission),
                    onClick = onPermission,
                    supportingContent = {
                        ServicePermissionLine(servicePermissionLabel(config.permission, templates), permission?.fullAccess == true)
                    },
                )
            }
        }
        if (config.pairedBrowsers.isEmpty()) {
            item(key = "browsers-heading") {
                Box(Modifier.animateItem()) { HomeGroupHeading(stringResource(R.string.remote_access_browsers)) }
            }
            item(key = "browsers-empty") {
                Box(Modifier.animateItem().padding(vertical = 24.dp, horizontal = 16.dp)) {
                    EmptyState(
                        icon = R.drawable.ic_monitor,
                        title = stringResource(R.string.remote_access_browsers_empty),
                        body = stringResource(R.string.remote_access_browsers_empty_body),
                    )
                }
            }
            if (addresses.isNotEmpty()) {
                item(key = "pair") {
                    RowGroup(title = null, modifier = Modifier.animateItem()) {
                        AppActionRow(
                            stringResource(R.string.remote_access_pair),
                            onClick = {
                                browsersAtPairing = config.pairedBrowsers.size
                                pairing = onStartPairing()
                            },
                            icon = R.drawable.ic_add,
                        )
                    }
                }
            }
        } else {
            item(key = "browsers") {
                RowGroup(
                    stringResource(R.string.remote_access_browsers),
                    modifier = Modifier.animateItem().animateContentSize(tween(SHORT_UI_TRANSITION_MS)),
                ) {
                    config.pairedBrowsers.forEach { browser ->
                        key(browser.id) {
                            BrowserRow(browser, onRemove = { removing = browser.id })
                        }
                    }
                    // Pairing adds a browser to this group, and needs the running server's address, so it
                    // sits at the end of the list and only while there is an address to pair through.
                    if (addresses.isNotEmpty()) {
                        AppActionRow(
                            stringResource(R.string.remote_access_pair),
                            onClick = {
                                browsersAtPairing = config.pairedBrowsers.size
                                pairing = onStartPairing()
                            },
                            icon = R.drawable.ic_add,
                        )
                    }
                    if (config.pairedBrowsers.size > 1) {
                        AppActionRow(
                            stringResource(R.string.remote_access_remove_all),
                            onClick = { removingAll = true },
                            icon = R.drawable.ic_delete,
                            destructive = true,
                        )
                    }
                }
            }
        }
    }
    if (regenerating) {
        AlertDialog(
            onDismissRequest = { regenerating = false },
            title = { Text(stringResource(R.string.remote_access_certificate_regenerate)) },
            text = { Text(stringResource(R.string.remote_access_certificate_regenerate_body)) },
            confirmButton = {
                ActionTextButton(onClick = { regenerating = false; onRegenerateCertificate() }) {
                    Text(stringResource(R.string.remote_access_certificate_regenerate_confirm))
                }
            },
            dismissButton = { ActionTextButton(onClick = { regenerating = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    pairing?.let { code ->
        PairingDialog(
            code = code,
            fingerprint = config.certificate?.metadata?.fingerprint,
            onNewCode = { pairing = onStartPairing() },
            onDismiss = {
                pairing = null
                onCancelPairing()
            },
        )
    }
    removing?.let { id ->
        val browser = config.pairedBrowsers.firstOrNull { it.id == id }
        if (browser == null) {
            removing = null
        } else {
            AlertDialog(
                onDismissRequest = { removing = null },
                title = { Text(stringResource(R.string.remote_access_remove_title, keepTogether(browser.displayName))) },
                text = { Text(stringResource(R.string.remote_access_remove_confirm, browser.displayName)) },
                confirmButton = {
                    ActionTextButton(
                        onClick = { removing = null; onRemoveBrowser(browser) },
                        contentColor = MaterialTheme.colorScheme.error,
                    ) {
                        Text(stringResource(R.string.remove))
                    }
                },
                dismissButton = { ActionTextButton(onClick = { removing = null }) { Text(stringResource(R.string.cancel)) } },
            )
        }
    }
    if (removingAll) {
        AlertDialog(
            onDismissRequest = { removingAll = false },
            title = { Text(stringResource(R.string.remote_access_remove_all_title)) },
            text = { Text(stringResource(R.string.remote_access_remove_all_confirm)) },
            confirmButton = {
                ActionTextButton(
                    onClick = { removingAll = false; onRemoveAllBrowsers() },
                    contentColor = MaterialTheme.colorScheme.error,
                ) {
                    Text(stringResource(R.string.remove))
                }
            },
            dismissButton = { ActionTextButton(onClick = { removingAll = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun BrowserRow(browser: PairedBrowser, onRemove: () -> Unit) {
    val format = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
    AppActionRow(
        label = browser.displayName,
        onClick = onRemove,
        value = stringResource(R.string.remove),
        supporting = browser.lastAccessAt?.let { stringResource(R.string.remote_access_last_access, format.format(Date(it))) }
            ?: stringResource(R.string.remote_access_paired_at, format.format(Date(browser.pairedAt))),
    )
}

/** One sentence in the error color saying why an enabled service is not running. */
@Composable
private fun ProblemLine(text: String) {
    Text(
        text,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.error,
    )
}

/** Each address on its own row; tapping copies it, and the end icon confirms the copy. */
@Composable
private fun AddressRows(addresses: List<String>) {
    val context = LocalContext.current
    val clipboard = rememberCopyConfirmation(context)
    val label = stringResource(R.string.access_address)
    RowGroup(label) {
        addresses.forEach { address ->
            AppActionRow(
                address,
                onClick = { clipboard.copy(label, address) },
                trailing = {
                    StateSwap(
                        targetState = clipboard.copied == address,
                        label = "address-copied",
                    ) { copied ->
                        AppIcon(if (copied) R.drawable.ic_check else R.drawable.ic_copy)
                    }
                },
            )
        }
    }
}

/**
 * The pairing dialog: the six-digit code, the certificate fingerprint to compare in the
 * browser, and the time left. An expired code is replaced only on request ("New code").
 */
@Composable
private fun PairingDialog(
    code: PairingCode,
    fingerprint: String?,
    onNewCode: () -> Unit,
    onDismiss: () -> Unit,
) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(code) {
        while (true) {
            now = System.currentTimeMillis()
            if (now >= code.expiresAt) break
            delay(1_000)
        }
    }
    val expired = now >= code.expiresAt
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.remote_access_pair)) },
        text = {
            // At large font sizes or in landscape the code, countdown and fingerprint outgrow
            // the dialog; the body scrolls so none of them is cut off.
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.remote_access_pair_body))
                StateSwap(
                    targetState = expired,
                    label = "pairing-code",
                ) { isExpired ->
                    if (isExpired) {
                        Text(stringResource(R.string.remote_access_pair_expired), color = MaterialTheme.colorScheme.error)
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                code.code.chunked(3).joinToString(" "),
                                style = MaterialTheme.typography.displaySmall,
                                fontFamily = FontFamily.Monospace,
                            )
                            val left = ((code.expiresAt - now).coerceAtLeast(0) + 999) / 1_000
                            Text(
                                stringResource(R.string.remote_access_pair_expires, "%d:%02d".format(left / 60, left % 60)),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                fingerprint?.let {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        FieldLabel(stringResource(R.string.remote_access_fingerprint))
                        Text(it, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        },
        confirmButton = {
            ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
        },
        dismissButton = {
            ActionTextButton(onClick = onNewCode) { Text(stringResource(R.string.remote_access_pair_new)) }
        },
    )
}
