package dev.zerotermux.settings.ui

import dev.zerotermux.common.ChoiceRow
import dev.zerotermux.common.SwitchRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.common.CenteredList
import dev.zerotermux.common.FieldLabel
import dev.zerotermux.common.RowGroup
import dev.zerotermux.common.stringResource
import dev.zerotermux.plugins.PluginKeyLayoutEntry
import dev.zerotermux.plugins.layout.TerminalLayoutFallback
import dev.zerotermux.plugins.layout.TerminalLayoutPause
import dev.zerotermux.settings.TerminalLayoutOption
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
    gestureMode: Boolean,
    onGestureMode: (Boolean) -> Unit,
    doubleTapChrome: Boolean,
    onDoubleTapChrome: (Boolean) -> Unit,
    /** The plugins' terminal layouts; the group shows only when there is one or one is picked. */
    layoutOptions: List<TerminalLayoutOption> = emptyList(),
    /** The picked layout's key; null is the default terminal. */
    layoutSelection: String? = null,
    onTerminalLayout: (String?) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    CenteredList(modifier) {
        item {
            RowGroup(title = null) {
                SwitchRow(
                    stringResource(R.string.terminal_cursor_blink),
                    checked = cursorBlink,
                    supporting = stringResource(R.string.terminal_cursor_blink_body),
                    onChecked = onCursorBlink,
                )
                SwitchRow(
                    stringResource(R.string.terminal_a11y_controls),
                    checked = accessibilityControls,
                    supporting = stringResource(R.string.terminal_a11y_controls_body),
                    onChecked = onAccessibilityControls,
                )
                SwitchRow(
                    stringResource(R.string.terminal_gesture_mode),
                    checked = gestureMode,
                    supporting = stringResource(R.string.terminal_gesture_mode_body),
                    onChecked = onGestureMode,
                )
                SwitchRow(
                    stringResource(R.string.terminal_double_tap_chrome),
                    checked = doubleTapChrome,
                    supporting = stringResource(R.string.terminal_double_tap_chrome_body),
                    onChecked = onDoubleTapChrome,
                )
                val label = stringResource(R.string.terminal_scrollback)
                val value = pluralStringResource(R.plurals.terminal_scrollback_value, scrollbackLines, scrollbackLines)
                Column(Modifier.padding(bottom = 16.dp)) {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        FieldLabel(label, modifier = Modifier.weight(1f))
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
            }
        }
        // Only the built-in layout means there is nothing to choose; the group appears once a
        // plugin offers another layout, or while a layout from a removed plugin is still chosen.
        if (keyLayouts.isNotEmpty() || keySelection != null) {
            item {
                RowGroup(
                    title = stringResource(R.string.terminal_key_layout),
                    modifier = Modifier.selectableGroup(),
                ) {
                    ChoiceRow(
                        label = stringResource(R.string.option_default),
                        selected = keySelection == null,
                        onClick = { onKeyLayout(null) },
                    )
                    keyLayouts.forEach { entry ->
                        ChoiceRow(
                            label = entry.name.resolve(),
                            selected = keySelection == entry.key,
                            supporting = entry.rows.firstOrNull()?.joinToString(" "),
                            onClick = { onKeyLayout(entry.key) },
                        )
                    }
                }
            }
        }
        // Installing a plugin never changes the terminal: its layouts only appear here, and the
        // default one is always the first choice, which is also the way back from any layout.
        if (layoutOptions.isNotEmpty()) {
            item {
                RowGroup(
                    title = stringResource(R.string.terminal_layout),
                    modifier = Modifier.selectableGroup(),
                ) {
                    ChoiceRow(
                        label = stringResource(R.string.option_default),
                        selected = layoutSelection == null,
                        onClick = { onTerminalLayout(null) },
                    )
                    layoutOptions.forEach { option ->
                        ChoiceRow(
                            label = option.name ?: stringResource(R.string.terminal_layout_removed),
                            selected = layoutSelection == option.key,
                            supporting = option.fallback?.let { fallbackText(it) },
                            onClick = { onTerminalLayout(option.key) },
                        )
                    }
                }
            }
        }
    }
}

/** Why the default terminal stands in for the picked layout, in the person's words. */
@Composable
private fun fallbackText(fallback: TerminalLayoutFallback): String = stringResource(
    when (fallback) {
        is TerminalLayoutFallback.Invalid -> R.string.terminal_layout_invalid
        TerminalLayoutFallback.Unavailable -> R.string.terminal_layout_unavailable
        is TerminalLayoutFallback.Paused -> when (fallback.by) {
            TerminalLayoutPause.Breaker -> R.string.terminal_layout_paused
            TerminalLayoutPause.Person -> R.string.terminal_layout_paused_by_person
        }
        is TerminalLayoutFallback.DrawFailed -> R.string.terminal_layout_draw_failed
        TerminalLayoutFallback.RepairMode -> R.string.terminal_layout_repair_mode
    },
)
