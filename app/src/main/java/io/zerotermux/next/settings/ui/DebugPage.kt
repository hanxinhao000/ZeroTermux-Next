package io.zerotermux.next.settings.ui

import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.ListItem
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import io.zerotermux.next.common.CenteredList
import io.zerotermux.next.common.stringResource

/** One switch of the debug page: example data, or a failure a mock backend should reproduce. */
internal class DebugToggle(val label: Int, val checked: Boolean, val onChange: (Boolean) -> Unit)

@Composable
internal fun DebugPage(toggles: List<DebugToggle>, modifier: Modifier = Modifier) {
    CenteredList(modifier) {
        toggles.forEach { toggle ->
            item { DebugSwitch(toggle.checked, toggle.onChange, toggle.label) }
        }
    }
}

@Composable
private fun DebugSwitch(checked: Boolean, onChange: (Boolean) -> Unit, label: Int) {
    ListItem(
        modifier = Modifier.toggleable(
            value = checked,
            role = Role.Switch,
            onValueChange = onChange,
        ),
        headlineContent = { Text(stringResource(label)) },
        trailingContent = { Switch(checked = checked, onCheckedChange = null) },
    )
}
