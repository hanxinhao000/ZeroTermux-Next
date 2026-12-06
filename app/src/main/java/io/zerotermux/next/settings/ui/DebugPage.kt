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
    modifier: Modifier = Modifier,
) {
    CenteredList(modifier) {
        item {
            ListItem(
                modifier = Modifier.toggleable(
                    value = showExamples,
                    role = Role.Switch,
                    onValueChange = onShowExamples,
                ),
                headlineContent = { Text(stringResource(R.string.demo_data)) },
                supportingContent = { Text(stringResource(R.string.demo_data_body)) },
                trailingContent = { Switch(checked = showExamples, onCheckedChange = null) },
            )
        }
    }
}
