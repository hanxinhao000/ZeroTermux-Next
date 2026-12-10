package dev.zerotermux.settings.ui

import dev.zerotermux.common.SwitchRow
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.common.CenteredList
import dev.zerotermux.common.SectionHeading
import dev.zerotermux.common.actionSelection
import dev.zerotermux.common.stringResource
import dev.zerotermux.plugins.PluginColorSchemeEntry
import dev.zerotermux.plugins.PluginKeyLayoutEntry
import dev.zerotermux.plugins.PluginTerminalColors
import dev.zerotermux.plugins.ui.resolve
import dev.zerotermux.terminal.terminalColor

/**
 * Terminal appearance: the color scheme and extra-keys layout in use, built-in defaults first,
 * then every contribution of an enabled plugin (doc/plugins.md). A null selection is the default.
 */
@Composable
internal fun TerminalSettingsPage(
    colorSchemes: List<PluginColorSchemeEntry>,
    keyLayouts: List<PluginKeyLayoutEntry>,
    colorSelection: String?,
    keySelection: String?,
    onColorScheme: (String?) -> Unit,
    onKeyLayout: (String?) -> Unit,
    cursorBlink: Boolean,
    onCursorBlink: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    CenteredList(modifier) {
        item {
            SwitchRow(
                stringResource(R.string.terminal_cursor_blink),
                checked = cursorBlink,
                supporting = stringResource(R.string.terminal_cursor_blink_body),
                onChecked = onCursorBlink,
            )
        }
        item {
            SectionHeading(
                stringResource(R.string.terminal_color_scheme),
                modifier = Modifier.padding(horizontal = 16.dp),
                style = MaterialTheme.typography.titleMedium,
            )
            Column(Modifier.selectableGroup()) {
                SchemeRow(
                    label = stringResource(R.string.option_default),
                    selected = colorSelection == null,
                    colors = null,
                    onClick = { onColorScheme(null) },
                )
                colorSchemes.forEach { entry ->
                    SchemeRow(
                        label = entry.name.resolve(),
                        selected = colorSelection == entry.key,
                        colors = entry.colors,
                        onClick = { onColorScheme(entry.key) },
                    )
                }
            }
        }
        item {
            SectionHeading(
                stringResource(R.string.terminal_key_layout),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                style = MaterialTheme.typography.titleMedium,
            )
            Column(Modifier.selectableGroup()) {
                KeyLayoutRow(
                    label = stringResource(R.string.option_default),
                    selected = keySelection == null,
                    preview = null,
                    onClick = { onKeyLayout(null) },
                )
                keyLayouts.forEach { entry ->
                    KeyLayoutRow(
                        label = entry.name.resolve(),
                        selected = keySelection == entry.key,
                        preview = entry.rows.firstOrNull()?.joinToString(" "),
                        onClick = { onKeyLayout(entry.key) },
                    )
                }
            }
        }
    }
}

@Composable
private fun SchemeRow(label: String, selected: Boolean, colors: PluginTerminalColors?, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(label) },
        leadingContent = {
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = selected, onClick = null)
                if (colors != null) {
                    // Background, foreground and the first ANSI colors, so the scheme reads at a glance.
                    listOf(colors.background, colors.foreground).plus(colors.ansi.take(4)).forEach { argb ->
                        Box(
                            Modifier.size(14.dp)
                                .background(terminalColor(argb), androidx.compose.foundation.shape.CircleShape),
                        )
                    }
                }
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.actionSelection(selected = selected, role = Role.RadioButton, onClick = onClick),
    )
}

@Composable
private fun KeyLayoutRow(label: String, selected: Boolean, preview: String?, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(label) },
        supportingContent = {
            preview?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        },
        leadingContent = { RadioButton(selected = selected, onClick = null) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.actionSelection(selected = selected, role = Role.RadioButton, onClick = onClick),
    )
}
