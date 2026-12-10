package dev.zerotermux.environment.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.pluralStringResource
import dev.zerotermux.common.stringResource
import dev.zerotermux.environment.LinuxEnvironment

/** Stopping ends the environment's sessions, so the body says how many are open. */
@Composable
internal fun StopEnvironmentDialog(
    environment: LinuxEnvironment,
    sessionCount: Int,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.stop_confirmation, environment.displayName())) },
        text = {
            Text(
                if (sessionCount > 0) {
                    pluralStringResource(R.plurals.stop_confirmation_sessions, sessionCount, sessionCount)
                } else {
                    stringResource(R.string.stop_confirmation_idle)
                },
            )
        },
        dismissButton = {
            ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
        confirmButton = {
            ActionTextButton(onClick = onConfirm) { Text(stringResource(R.string.stop)) }
        },
    )
}

@Composable
internal fun DeleteEnvironmentDialog(
    environment: LinuxEnvironment,
    hasSessions: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.delete_environment_confirmation, environment.displayName())) },
        text = {
            Text(
                stringResource(
                    if (hasSessions) R.string.delete_environment_active else R.string.delete_environment_idle,
                ),
            )
        },
        dismissButton = {
            ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
        confirmButton = {
            ActionTextButton(onClick = onConfirm, contentColor = MaterialTheme.colorScheme.error) {
                Text(stringResource(R.string.delete_environment))
            }
        },
    )
}

@Composable
internal fun BatchDeleteDialog(
    selected: List<LinuxEnvironment>,
    /** Names of the SSH hosts in the same selection. */
    hostNames: List<String>,
    affectedSessions: Int,
    enabled: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val count = selected.size + hostNames.size
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            // With one item selected the dialog names it, like the single delete does.
            Text(
                when {
                    count == 1 -> stringResource(
                        R.string.delete_environment_confirmation,
                        selected.singleOrNull()?.displayName() ?: hostNames.single(),
                    )
                    hostNames.isEmpty() -> pluralStringResource(R.plurals.batch_delete_confirmation, count, count)
                    else -> pluralStringResource(R.plurals.batch_delete_items_confirmation, count, count)
                },
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (selected.isNotEmpty()) {
                    Text(stringResource(R.string.batch_delete_configs_only))
                }
                if (affectedSessions > 0) {
                    Text(pluralStringResource(R.plurals.batch_delete_sessions, affectedSessions, affectedSessions))
                }
                if (hostNames.isNotEmpty()) {
                    Text(stringResource(R.string.batch_delete_ssh_hosts))
                }
            }
        },
        dismissButton = {
            ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
        confirmButton = {
            ActionTextButton(enabled = enabled, onClick = onConfirm, contentColor = MaterialTheme.colorScheme.error) {
                Text(stringResource(R.string.action_delete))
            }
        },
    )
}

@Composable
internal fun BatchExportResultDialog(exported: Int, requested: Int, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.action_export)) },
        text = {
            Text(
                if (exported == requested) {
                    pluralStringResource(R.plurals.batch_export_success, exported, exported)
                } else {
                    stringResource(R.string.batch_export_result, exported, requested)
                },
            )
        },
        confirmButton = {
            ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
        },
    )
}
