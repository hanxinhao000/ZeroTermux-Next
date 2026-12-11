package dev.zerotermux.environment.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import dev.zerotermux.R
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import dev.zerotermux.common.plainText
import dev.zerotermux.common.stringResource
import dev.zerotermux.environment.RuntimeChecks
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind

/** The environment's name. Its runtime is changed from the details page's Manage group. */
@Composable
internal fun EditEnvironmentDialog(
    environment: LinuxEnvironment,
    onDismiss: () -> Unit,
    onSave: (name: String) -> Unit,
) {
    val previous = environment.displayName().plainText()
    var name by rememberSaveable(environment.id) { mutableStateOf(previous) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.edit_environment)) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                modifier = Modifier.fillMaxWidth(),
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
            ) { Text(stringResource(R.string.save)) }
        },
    )
}

/**
 * Which runtime starts a rootfs environment. A running environment is stopped first, and the
 * save button says so. Moving into chroot hands files made by other users to root, and moving out
 * of it (only offered while debug tools allow it) may leave some programs unable to run, so saving
 * either asks first and says which.
 */
@Composable
internal fun RuntimeDialog(
    environment: LinuxEnvironment,
    /** Whether debug tools let chroot environments move back; the texts then leave out that they cannot. */
    chrootCanLeave: Boolean,
    checks: RuntimeChecks,
    onRequestRoot: () -> Unit,
    onDismiss: () -> Unit,
    onSave: (RuntimeKind) -> Unit,
) {
    var runtime by rememberSaveable(environment.id) { mutableStateOf(environment.runtime) }
    var confirming by rememberSaveable(environment.id) { mutableStateOf(false) }
    val changed = runtime != environment.runtime
    val stopsFirst = changed && environment.status == EnvironmentStatus.Running
    if (confirming) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text(stringResource(R.string.runtime_switch_title, stringResource(runtime.shortLabel))) },
            text = {
                Text(
                    stringResource(
                        when {
                            runtime != RuntimeKind.Chroot -> R.string.runtime_from_chroot_body
                            chrootCanLeave -> R.string.runtime_to_chroot_body_switchable
                            else -> R.string.runtime_to_chroot_body
                        },
                    ),
                )
            },
            dismissButton = {
                ActionTextButton(onClick = { confirming = false }) { Text(stringResource(R.string.cancel)) }
            },
            confirmButton = {
                ActionTextButton(onClick = { onSave(runtime) }) {
                    Text(
                        stringResource(
                            if (stopsFirst) R.string.runtime_switch_stop_confirm else R.string.runtime_switch_confirm,
                        ),
                    )
                }
            },
        )
        return
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.runtime_method)) },
        text = {
            // Scrolls when large text makes the options taller than the dialog.
            Column(Modifier.verticalScroll(rememberScrollState())) {
                RuntimeChoice(
                    selected = runtime,
                    onSelect = { runtime = it },
                    chrootCanLeave = chrootCanLeave,
                    checks = checks,
                    declared = environment.declaredRuntimes,
                    onRequestRoot = onRequestRoot,
                )
            }
        },
        dismissButton = {
            ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
        confirmButton = {
            ActionTextButton(
                onClick = {
                    if (runtime == RuntimeKind.Chroot || environment.runtime == RuntimeKind.Chroot) {
                        confirming = true
                    } else {
                        onSave(runtime)
                    }
                },
                enabled = changed,
            ) {
                AnimatedContent(
                    targetState = stopsFirst,
                    transitionSpec = { fadeIn(tween(SHORT_UI_TRANSITION_MS)) togetherWith fadeOut(tween(SHORT_UI_TRANSITION_MS)) },
                    label = "save label",
                ) { stopping ->
                    Text(stringResource(if (stopping) R.string.stop_and_save else R.string.save))
                }
            }
        },
    )
}
