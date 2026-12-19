package dev.zerotermux.settings.ui

import dev.zerotermux.common.ThemeMode
import dev.zerotermux.common.facts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.zerotermux.BuildConfig
import dev.zerotermux.R
import dev.zerotermux.ai.AiSettings
import dev.zerotermux.common.AppActionRow
import dev.zerotermux.common.CenteredList
import dev.zerotermux.common.ChoiceRow
import dev.zerotermux.common.Reveal
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.RowGroup
import dev.zerotermux.common.INLINE_ICON_SIZE
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import dev.zerotermux.common.SegmentOption
import dev.zerotermux.common.SegmentedChoice
import dev.zerotermux.common.SwitchRow
import dev.zerotermux.common.ThemeColor
import dev.zerotermux.common.actionSelection
import dev.zerotermux.common.appearanceColorScheme
import dev.zerotermux.common.pluralStringResource
import dev.zerotermux.common.stringResource
import dev.zerotermux.common.supportsSystemColors
import dev.zerotermux.plugins.PluginSettingsRow
import dev.zerotermux.plugins.ui.resolve
import androidx.compose.runtime.key
import dev.zerotermux.settings.AppLanguage
import dev.zerotermux.settings.AppearanceSettings
import dev.zerotermux.settings.Destination
import dev.zerotermux.settings.HomeDisplaySettings
import dev.zerotermux.sync.SyncConfiguration

@Composable
internal fun SettingsPage(
    appearance: AppearanceSettings,
    terminalSchemeName: String,
    onAppearance: () -> Unit,
    language: AppLanguage,
    onLanguage: () -> Unit,
    missingPermissions: Int,
    onPermissions: () -> Unit,
    onTerminal: () -> Unit,
    terminalSummary: String?,
    sync: SyncConfiguration?,
    onSync: () -> Unit,
    /** How many SSH keys are saved; null when the saved keys cannot be read. */
    sshKeys: Int?,
    onSshKeys: () -> Unit,
    /** How many runtime configurations there are; null when the saved ones cannot be read. */
    runtimeProfiles: Int?,
    onRuntimeProfiles: () -> Unit,
    ai: AiSettings,
    onAi: () -> Unit,
    /** The permission templates MCP services and remote access choose from; [accessTemplates] counts them. */
    accessTemplates: Int,
    onAccessTemplates: () -> Unit,
    /** The MCP row's value: "Off" or how many services there are. */
    mcpSummary: String,
    onMcp: () -> Unit,
    /** The remote access row's value: "Off" or "On". */
    remoteAccessSummary: String,
    onRemoteAccess: () -> Unit,
    onAbout: () -> Unit,
    /** The version a found update would install; the About row then says so instead of the version. */
    newVersion: String? = null,
    onDebug: (() -> Unit)?,
    /** Opens the app again in repair mode; asked first, since plugins stop for the session. */
    onRepairMode: () -> Unit,
    /** The last group: rows plugins provide (`settings.entries@1`); the group is absent while there are none. */
    pluginRows: List<PluginSettingsRow> = emptyList(),
    onPluginRow: (PluginSettingsRow) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var confirmRepair by rememberSaveable { mutableStateOf(false) }
    if (confirmRepair) {
        AlertDialog(
            onDismissRequest = { confirmRepair = false },
            title = { Text(stringResource(R.string.repair_reopen_confirm)) },
            text = { Text(stringResource(R.string.repair_reopen_body)) },
            dismissButton = {
                ActionTextButton(onClick = { confirmRepair = false }) { Text(stringResource(R.string.cancel)) }
            },
            confirmButton = {
                ActionTextButton(
                    onClick = {
                        confirmRepair = false
                        onRepairMode()
                    },
                ) { Text(stringResource(R.string.repair_reopen_action)) }
            },
        )
    }
    CenteredList(modifier) {
        item {
            Column {
                AppActionRow(
                    label = stringResource(R.string.appearance_settings),
                    value = facts(stringResource(appearance.mode.label), stringResource(appearance.color.label), terminalSchemeName),
                    onClick = onAppearance,
                )
                AppActionRow(
                    label = stringResource(R.string.permissions),
                    value = if (missingPermissions == 0) stringResource(R.string.permissions_all_allowed)
                    else pluralStringResource(R.plurals.permissions_missing, missingPermissions, missingPermissions),
                    onClick = onPermissions,
                )
                AppActionRow(
                    label = stringResource(R.string.language),
                    value = stringResource(language.label),
                    onClick = onLanguage,
                )
                AppActionRow(
                    label = stringResource(R.string.terminal),
                    value = terminalSummary,
                    onClick = onTerminal,
                )
                AppActionRow(
                    label = stringResource(R.string.sync),
                    value = if (sync == null) stringResource(R.string.sync_not_configured)
                    else stringResource(sync.method.label),
                    onClick = onSync,
                )
                AppActionRow(
                    label = stringResource(R.string.runtime_profiles),
                    value = if (runtimeProfiles == null) stringResource(R.string.stored_data_unreadable)
                    else pluralStringResource(R.plurals.runtime_profiles_count, runtimeProfiles, runtimeProfiles),
                    onClick = onRuntimeProfiles,
                )
                AppActionRow(
                    label = stringResource(R.string.ssh_keys),
                    value = when (sshKeys) {
                        null -> stringResource(R.string.stored_data_unreadable)
                        0 -> stringResource(R.string.ssh_keys_none)
                        else -> pluralStringResource(R.plurals.ssh_keys_count, sshKeys, sshKeys)
                    },
                    onClick = onSshKeys,
                )
                AppActionRow(
                    label = stringResource(R.string.ai_assistant),
                    value = when {
                        !ai.enabled -> stringResource(R.string.ai_off)
                        ai.connection == null -> stringResource(R.string.ai_no_connection)
                        else -> ai.connection.model
                    },
                    onClick = onAi,
                )
                AppActionRow(label = stringResource(R.string.mcp), value = mcpSummary, onClick = onMcp)
                AppActionRow(label = stringResource(R.string.remote_access), value = remoteAccessSummary, onClick = onRemoteAccess)
                AppActionRow(
                    label = stringResource(R.string.access_templates),
                    value = pluralStringResource(R.plurals.access_templates_count, accessTemplates, accessTemplates),
                    onClick = onAccessTemplates,
                )
                if (onDebug != null) AppActionRow(label = stringResource(R.string.debug_tools), onClick = onDebug)
                AppActionRow(label = stringResource(R.string.repair_reopen), onClick = { confirmRepair = true })
                AppActionRow(
                    label = stringResource(R.string.about),
                    value = newVersion?.let { stringResource(R.string.update_available, it) }
                        ?: stringResource(R.string.version_name, BuildConfig.VERSION_NAME),
                    valueColor = if (newVersion != null) MaterialTheme.colorScheme.primary else null,
                    onClick = onAbout,
                )
            }
        }
        item(key = "plugin-rows") {
            Reveal(visible = pluginRows.isNotEmpty(), modifier = Modifier.padding(top = 16.dp)) {
                RowGroup(title = stringResource(R.string.plugins)) {
                    pluginRows.forEach { row ->
                        key(row.key) {
                            val name = row.plugin.manifest.name.resolve()
                            val title = row.title.resolve()
                            if (row is PluginSettingsRow.Toggle) {
                                SwitchRow(
                                    label = title,
                                    checked = row.checked == true,
                                    supporting = name,
                                    enabled = row.checked != null,
                                    onChecked = { onPluginRow(row) },
                                )
                            } else {
                                AppActionRow(
                                    label = title,
                                    value = name.takeIf { row !is PluginSettingsRow.OwnPage },
                                    onClick = { onPluginRow(row) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun LanguageSettings(selected: AppLanguage, onChange: (AppLanguage) -> Unit, modifier: Modifier = Modifier) {
    CenteredList(modifier) {
        item {
            RowGroup(title = null, modifier = Modifier.selectableGroup()) {
                AppLanguage.entries.forEach { language ->
                    ChoiceRow(stringResource(language.label), selected = selected == language, onClick = { onChange(language) })
                }
            }
        }
    }
}

@Composable
internal fun StartPageSettings(selected: Destination, onChange: (Destination) -> Unit, modifier: Modifier = Modifier) {
    CenteredList(modifier) {
        item {
            RowGroup(title = null, modifier = Modifier.selectableGroup()) {
                Destination.entries.forEach { page ->
                    ChoiceRow(stringResource(page.label), selected = selected == page, onClick = { onChange(page) })
                }
            }
        }
    }
}

@Composable
internal fun HomeDisplayPage(
    settings: HomeDisplaySettings,
    onChange: (HomeDisplaySettings) -> Unit,
    modifier: Modifier = Modifier,
) {
    CenteredList(modifier) {
        item { HomeDisplaySwitches(settings, onChange) }
        item { HomeDisplayOrder(settings, onChange) }
    }
}

/** Which groups the Environments page lists; the first-run steps and Settings share these rows. */
@Composable
internal fun HomeDisplaySwitches(settings: HomeDisplaySettings, onChange: (HomeDisplaySettings) -> Unit) {
    RowGroup(title = null) {
        // One group always stays on: turning off the only one left switches the other on.
        SwitchRow(stringResource(R.string.show_local_environments), settings.showLocal) {
            onChange(settings.copy(showLocal = it, showSsh = settings.showSsh || !it))
        }
        SwitchRow(stringResource(R.string.show_ssh_hosts), settings.showSsh) {
            onChange(settings.copy(showSsh = it, showLocal = settings.showLocal || !it))
        }
    }
}

/**
 * Which of the two groups comes first; it exists only while both are shown. [heading] draws the
 * title in the hosting page's own heading style; null keeps the group's.
 */
@Composable
internal fun HomeDisplayOrder(
    settings: HomeDisplaySettings,
    onChange: (HomeDisplaySettings) -> Unit,
    modifier: Modifier = Modifier,
    heading: (@Composable (String) -> Unit)? = null,
) {
    Reveal(visible = settings.showLocal && settings.showSsh) {
        val title = stringResource(R.string.home_group_order)
        Column(modifier) {
            heading?.invoke(title)
            RowGroup(title.takeIf { heading == null }, modifier = Modifier.selectableGroup()) {
                ChoiceRow(
                    stringResource(R.string.local_first),
                    selected = !settings.sshFirst,
                    onClick = { onChange(settings.copy(sshFirst = false)) },
                    tag = stringResource(R.string.option_default),
                )
                ChoiceRow(
                    stringResource(R.string.ssh_first),
                    selected = settings.sshFirst,
                    onClick = { onChange(settings.copy(sshFirst = true)) },
                )
            }
        }
    }
}

/** The theme color's name, as the color picker and the Appearance row's summary show it. */
internal val ThemeColor.label: Int
    get() = when (this) {
        ThemeColor.System -> R.string.system_colors
        ThemeColor.Blue -> R.string.blue_theme
        ThemeColor.Green -> R.string.green_theme
        ThemeColor.Terracotta -> R.string.terracotta_theme
    }

/** The appearance mode's name, as the mode buttons and the Appearance row's summary show it. */
internal val ThemeMode.label: Int
    get() = when (this) {
        ThemeMode.System -> R.string.system_theme
        ThemeMode.Light -> R.string.light_theme
        ThemeMode.Dark -> R.string.dark_theme
    }

@Composable
internal fun AppearanceModes(
    selected: ThemeMode,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    onSelect: (ThemeMode) -> Unit,
) {
    SegmentedChoice(
        options = listOf(
            SegmentOption(stringResource(ThemeMode.System.label), R.drawable.ic_theme_system,
                compactLabel = stringResource(R.string.system_theme_compact)),
            SegmentOption(stringResource(ThemeMode.Light.label), R.drawable.ic_theme_light),
            SegmentOption(stringResource(ThemeMode.Dark.label), R.drawable.ic_theme_dark),
        ),
        selected = selected.ordinal,
        onSelect = { onSelect(ThemeMode.entries[it]) },
        modifier = Modifier.padding(top = 8.dp),
        containerColor = containerColor,
    )
}

@Composable
internal fun AppearanceColors(selected: ThemeColor, dark: Boolean, onSelect: (ThemeColor) -> Unit) {
    val options = ThemeColor.entries.filter { it != ThemeColor.System || supportsSystemColors }
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 8.dp).selectableGroup()) {
        val columns = if (maxWidth < 300.dp || LocalDensity.current.fontScale >= 1.5f) 2 else options.size
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            options.chunked(columns).forEach { row ->
                Row(Modifier.fillMaxWidth()) {
                    row.forEach { color ->
                        val active = selected == color
                        val palette = appearanceColorScheme(context, color, dark)
                        val label = color.label
                        Column(
                            modifier = Modifier.weight(1f).heightIn(min = 64.dp)
                                .actionSelection(
                                    selected = active,
                                    role = Role.RadioButton,
                                    onClick = { onSelect(color) },
                                )
                                .padding(horizontal = 4.dp, vertical = 8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Box(
                                Modifier.size(38.dp)
                                    .border(2.dp, if (active) colors.primary else Color.Transparent, CircleShape)
                                    .padding(4.dp)
                                    .background(palette.primary, CircleShape),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (active) {
                                    Icon(
                                        painterResource(R.drawable.ic_check),
                                        contentDescription = null,
                                        tint = palette.onPrimary,
                                        modifier = Modifier.size(INLINE_ICON_SIZE),
                                    )
                                }
                            }
                            Text(
                                text = stringResource(label),
                                style = MaterialTheme.typography.labelMedium,
                                color = if (active) colors.onSurface else colors.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                    repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}
