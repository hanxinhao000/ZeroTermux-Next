package io.zerotermux.next.settings.ui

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
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import io.zerotermux.next.BuildConfig
import io.zerotermux.next.R
import io.zerotermux.next.ai.AiSettings
import io.zerotermux.next.common.AppActionRow
import io.zerotermux.next.common.CenteredList
import io.zerotermux.next.common.ChoiceRow
import io.zerotermux.next.common.SHORT_UI_TRANSITION_MS
import io.zerotermux.next.common.SectionHeading
import io.zerotermux.next.common.SegmentOption
import io.zerotermux.next.common.SegmentedChoice
import io.zerotermux.next.common.ThemeColor
import io.zerotermux.next.common.ThemeMode
import io.zerotermux.next.common.actionSelection
import io.zerotermux.next.common.appearanceColorScheme
import io.zerotermux.next.common.pluralStringResource
import io.zerotermux.next.common.stringResource
import io.zerotermux.next.common.supportsSystemColors
import io.zerotermux.next.settings.AppLanguage
import io.zerotermux.next.settings.AppearanceSettings
import io.zerotermux.next.settings.Destination
import io.zerotermux.next.settings.HomeDisplaySettings
import io.zerotermux.next.sync.SyncConfiguration

@Composable
internal fun SettingsPage(
    appearance: AppearanceSettings,
    dark: Boolean,
    onAppearance: (AppearanceSettings) -> Unit,
    startPage: Destination,
    onStartPage: () -> Unit,
    language: AppLanguage,
    onLanguage: () -> Unit,
    missingPermissions: Int,
    onPermissions: () -> Unit,
    onHomeDisplay: () -> Unit,
    onTerminal: () -> Unit,
    terminalSummary: String?,
    sync: SyncConfiguration?,
    onSync: () -> Unit,
    sshKeys: Int,
    onSshKeys: () -> Unit,
    runtimeProfiles: Int,
    onRuntimeProfiles: () -> Unit,
    ai: AiSettings,
    onAi: () -> Unit,
    onAbout: () -> Unit,
    onDebug: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    CenteredList(modifier) {
        item {
            SectionHeading(
                stringResource(R.string.appearance),
                modifier = Modifier.padding(horizontal = 16.dp),
                style = MaterialTheme.typography.titleMedium,
            )
            AppearanceModes(appearance.mode) { onAppearance(appearance.copy(mode = it)) }
        }
        item {
            SectionHeading(
                stringResource(R.string.theme_color),
                modifier = Modifier.padding(horizontal = 16.dp),
                style = MaterialTheme.typography.titleMedium,
            )
            AppearanceColors(appearance.color, dark) { onAppearance(appearance.copy(color = it)) }
        }
        item {
            Column(Modifier.padding(top = 12.dp)) {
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
                    label = stringResource(R.string.start_page),
                    value = stringResource(startPage.label),
                    onClick = onStartPage,
                )
                AppActionRow(label = stringResource(R.string.home_display), onClick = onHomeDisplay)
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
                    value = pluralStringResource(R.plurals.runtime_profiles_count, runtimeProfiles, runtimeProfiles),
                    onClick = onRuntimeProfiles,
                )
                AppActionRow(
                    label = stringResource(R.string.ssh_keys),
                    value = if (sshKeys == 0) stringResource(R.string.ssh_keys_none)
                    else pluralStringResource(R.plurals.ssh_keys_count, sshKeys, sshKeys),
                    onClick = onSshKeys,
                )
                AppActionRow(
                    label = stringResource(R.string.ai_assistant),
                    value = when {
                        !ai.enabled -> stringResource(R.string.ai_off)
                        ai.connection == null -> stringResource(R.string.ai_no_connection)
                        else -> stringResource(ai.connection.format.label)
                    },
                    onClick = onAi,
                )
                if (onDebug != null) AppActionRow(label = stringResource(R.string.debug_tools), onClick = onDebug)
                AppActionRow(
                    label = stringResource(R.string.about),
                    value = stringResource(R.string.version_name, BuildConfig.VERSION_NAME),
                    onClick = onAbout,
                )
            }
        }
    }
}

@Composable
internal fun LanguageSettings(selected: AppLanguage, onChange: (AppLanguage) -> Unit, modifier: Modifier = Modifier) {
    CenteredList(modifier) {
        item {
            Column(Modifier.selectableGroup()) {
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
            Column(Modifier.selectableGroup()) {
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
        item {
            // One group always stays on: turning off the only one left switches the other on.
            DisplayToggle(R.string.show_local_environments, settings.showLocal) {
                onChange(settings.copy(showLocal = it, showSsh = settings.showSsh || !it))
            }
            DisplayToggle(R.string.show_ssh_hosts, settings.showSsh) {
                onChange(settings.copy(showSsh = it, showLocal = settings.showLocal || !it))
            }
        }
        item {
            AnimatedVisibility(
                visible = settings.showLocal && settings.showSsh,
                enter = fadeIn(tween(SHORT_UI_TRANSITION_MS)) + expandVertically(tween(SHORT_UI_TRANSITION_MS)),
                exit = fadeOut(tween(SHORT_UI_TRANSITION_MS)) + shrinkVertically(tween(SHORT_UI_TRANSITION_MS)),
            ) {
              Column {
                SectionHeading(
                    stringResource(R.string.home_group_order),
                    modifier = Modifier.padding(start = 16.dp, top = 12.dp),
                    style = MaterialTheme.typography.titleMedium,
                )
                Column(Modifier.selectableGroup()) {
                    ChoiceRow(
                        stringResource(R.string.local_first),
                        selected = !settings.sshFirst,
                        onClick = { onChange(settings.copy(sshFirst = false)) },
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
    }
}

@Composable
private fun DisplayToggle(label: Int, checked: Boolean, onChecked: (Boolean) -> Unit) {
    ListItem(
        modifier = Modifier.toggleable(value = checked, role = Role.Switch, onValueChange = onChecked),
        headlineContent = { Text(stringResource(label)) },
        trailingContent = { Switch(checked = checked, onCheckedChange = null) },
    )
}

@Composable
private fun AppearanceModes(selected: ThemeMode, onSelect: (ThemeMode) -> Unit) {
    SegmentedChoice(
        options = listOf(
            SegmentOption(stringResource(R.string.system_theme), R.drawable.ic_theme_system,
                compactLabel = stringResource(R.string.system_theme_compact)),
            SegmentOption(stringResource(R.string.light_theme), R.drawable.ic_theme_light),
            SegmentOption(stringResource(R.string.dark_theme), R.drawable.ic_theme_dark),
        ),
        selected = selected.ordinal,
        onSelect = { onSelect(ThemeMode.entries[it]) },
        modifier = Modifier.padding(top = 8.dp),
    )
}

@Composable
private fun AppearanceColors(selected: ThemeColor, dark: Boolean, onSelect: (ThemeColor) -> Unit) {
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
                        val label = when (color) {
                            ThemeColor.System -> R.string.system_colors
                            ThemeColor.Blue -> R.string.blue_theme
                            ThemeColor.Green -> R.string.green_theme
                            ThemeColor.Terracotta -> R.string.terracotta_theme
                        }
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
                                        modifier = Modifier.size(18.dp),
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
