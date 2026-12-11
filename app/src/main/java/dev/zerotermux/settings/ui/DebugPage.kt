package dev.zerotermux.settings.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import dev.zerotermux.R
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.CenteredList
import dev.zerotermux.common.SwitchRow
import dev.zerotermux.common.stringResource

/**
 * One switch of the debug page: example data, or a failure a mock backend should reproduce.
 * [warning], when set, is what turning the switch on risks; it is shown and confirmed first.
 */
internal class DebugToggle(
    val label: Int,
    val checked: Boolean,
    val warning: Int? = null,
    val onChange: (Boolean) -> Unit,
)

@Composable
internal fun DebugPage(toggles: List<DebugToggle>, modifier: Modifier = Modifier) {
    var confirming by rememberSaveable { mutableStateOf<Int?>(null) }
    CenteredList(modifier) {
        toggles.forEach { toggle ->
            item {
                SwitchRow(
                    label = stringResource(toggle.label),
                    checked = toggle.checked,
                    onChecked = { on ->
                        if (on && toggle.warning != null) confirming = toggle.label else toggle.onChange(on)
                    },
                )
            }
        }
    }
    val pending = toggles.find { it.label == confirming }
    val warning = pending?.warning
    if (pending != null && warning != null) {
        AlertDialog(
            onDismissRequest = { confirming = null },
            title = { Text(stringResource(pending.label)) },
            text = { Text(stringResource(warning)) },
            dismissButton = {
                ActionTextButton(onClick = { confirming = null }) { Text(stringResource(R.string.cancel)) }
            },
            confirmButton = {
                ActionTextButton(
                    onClick = {
                        pending.onChange(true)
                        confirming = null
                    },
                ) { Text(stringResource(R.string.turn_on)) }
            },
        )
    }
}
