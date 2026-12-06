package io.zerotermux.next.environment.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import io.zerotermux.next.R
import io.zerotermux.next.common.ActionTextButton
import io.zerotermux.next.common.displayName
import io.zerotermux.next.common.plainText
import io.zerotermux.next.common.stringResource
import io.zerotermux.next.environment.LinuxEnvironment

@Composable
internal fun RenameEnvironmentDialog(
    environment: LinuxEnvironment,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    val previous = environment.displayName().plainText()
    var name by rememberSaveable(environment.id) { mutableStateOf(previous) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.rename_environment)) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(R.string.environment_name)) },
                singleLine = true,
            )
        },
        dismissButton = {
            ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
        confirmButton = {
            ActionTextButton(
                onClick = { onSave(name.trim()) },
                enabled = name.isNotBlank() && name.trim() != previous,
            ) {
                Text(stringResource(R.string.save_environment_name))
            }
        },
    )
}
