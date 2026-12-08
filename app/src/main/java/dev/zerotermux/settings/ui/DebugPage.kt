package dev.zerotermux.settings.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.zerotermux.common.CenteredList
import dev.zerotermux.common.SwitchRow
import dev.zerotermux.common.stringResource

/** One switch of the debug page: example data, or a failure a mock backend should reproduce. */
internal class DebugToggle(val label: Int, val checked: Boolean, val onChange: (Boolean) -> Unit)

@Composable
internal fun DebugPage(toggles: List<DebugToggle>, modifier: Modifier = Modifier) {
    CenteredList(modifier) {
        toggles.forEach { toggle ->
            item {
                SwitchRow(
                    label = stringResource(toggle.label),
                    checked = toggle.checked,
                    onChecked = toggle.onChange,
                )
            }
        }
    }
}
