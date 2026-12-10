package dev.zerotermux.settings.ui

import dev.zerotermux.common.SwitchRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.common.CenteredList
import dev.zerotermux.common.SectionHeading
import dev.zerotermux.common.actionSelection
import dev.zerotermux.common.stringResource
import dev.zerotermux.plugins.PluginKeyLayoutEntry
import dev.zerotermux.plugins.ui.resolve

/**
 * Terminal behavior: whether the cursor blinks, and the extra-keys layout in use, the built-in
 * one first, then every layout an enabled plugin contributes (doc/plugins.md). A null selection
 * is the built-in layout. How the terminal looks is on the Appearance page.
 */
@Composable
internal fun TerminalSettingsPage(
    keyLayouts: List<PluginKeyLayoutEntry>,
    keySelection: String?,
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
