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
import dev.zerotermux.plugins.SCROLLBACK_CHOICES
import dev.zerotermux.common.pluralStringResource
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.Alignment
import androidx.compose.material3.Slider
import androidx.compose.foundation.layout.fillMaxWidth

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
    /** Scrollback lines new sessions keep, one of [SCROLLBACK_CHOICES]. */
    scrollbackLines: Int,
    onScrollbackLines: (Int) -> Unit,
    accessibilityControls: Boolean,
    onAccessibilityControls: (Boolean) -> Unit,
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
            SwitchRow(
                stringResource(R.string.terminal_a11y_controls),
                checked = accessibilityControls,
                supporting = stringResource(R.string.terminal_a11y_controls_body),
                onChecked = onAccessibilityControls,
            )
        }
        item {
            val label = stringResource(R.string.terminal_scrollback)
            val value = pluralStringResource(R.plurals.terminal_scrollback_value, scrollbackLines, scrollbackLines)
            Row(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SectionHeading(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Slider(
                value = SCROLLBACK_CHOICES.indexOf(scrollbackLines).coerceAtLeast(0).toFloat(),
                onValueChange = { onScrollbackLines(SCROLLBACK_CHOICES[Math.round(it)]) },
                valueRange = 0f..(SCROLLBACK_CHOICES.size - 1).toFloat(),
                steps = SCROLLBACK_CHOICES.size - 2,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).semantics {
                    contentDescription = label
                    stateDescription = value
                },
            )
            Text(
                stringResource(R.string.terminal_scrollback_body),
                modifier = Modifier.padding(horizontal = 16.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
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
