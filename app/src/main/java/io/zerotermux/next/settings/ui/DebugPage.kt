package io.zerotermux.next.settings.ui

import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.ListItem
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import io.zerotermux.next.R
import io.zerotermux.next.common.CenteredList
import io.zerotermux.next.common.stringResource

@Composable
internal fun DebugPage(
    showExamples: Boolean,
    onShowExamples: (Boolean) -> Unit,
    keyNotResponding: Boolean,
    onKeyNotResponding: (Boolean) -> Unit,
    rejectSecrets: Boolean,
    onRejectSecrets: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    CenteredList(modifier) {
        item { DebugSwitch(showExamples, onShowExamples, R.string.demo_data) }
        item { DebugSwitch(keyNotResponding, onKeyNotResponding, R.string.debug_key_not_responding) }
        item { DebugSwitch(rejectSecrets, onRejectSecrets, R.string.debug_reject_secrets) }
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
