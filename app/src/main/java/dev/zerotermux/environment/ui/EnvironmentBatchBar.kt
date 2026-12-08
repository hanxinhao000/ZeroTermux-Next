package dev.zerotermux.environment.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBarDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.AppIcon
import dev.zerotermux.common.stringResource

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EnvironmentBatchBar(
    /** The .ztpreview export is a mock feature; it is not offered while example data is off. */
    showExport: Boolean,
    canExport: Boolean,
    canDelete: Boolean,
    onExport: () -> Unit,
    onDelete: () -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(
            Modifier.fillMaxWidth().windowInsetsPadding(NavigationBarDefaults.windowInsets)
                .padding(horizontal = 16.dp, vertical = 4.dp),
        ) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (showExport) {
                    ActionTextButton(onClick = onExport, enabled = canExport, modifier = Modifier.heightIn(min = 48.dp)) {
                        AppIcon(R.drawable.ic_export, modifier = Modifier.padding(end = 8.dp))
                        Text(stringResource(R.string.action_export))
                    }
                }
                ActionTextButton(
                    onClick = onDelete,
                    enabled = canDelete,
                    contentColor = MaterialTheme.colorScheme.error,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    AppIcon(R.drawable.ic_delete, modifier = Modifier.padding(end = 8.dp))
                    Text(stringResource(R.string.action_delete))
                }
            }
        }
    }
}
