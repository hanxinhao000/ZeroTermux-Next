package dev.zerotermux.environment.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import dev.zerotermux.common.plainText
import dev.zerotermux.common.stringResource
import dev.zerotermux.environment.RuntimeChecks
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind

/**
 * The environment's name and, for a rootfs environment, which runtime starts it. Both runtimes use
 * the same files, so switching only restarts.
 */
@Composable
internal fun EditEnvironmentDialog(
    environment: LinuxEnvironment,
    checks: RuntimeChecks,
    onRequestRoot: () -> Unit = {},
    onDismiss: () -> Unit,
    /** Each argument is null when it was left as it was. */
    onSave: (name: String?, runtime: RuntimeKind?) -> Unit,
) {
    val previous = environment.displayName().plainText()
    var name by rememberSaveable(environment.id) { mutableStateOf(previous) }
    var runtime by rememberSaveable(environment.id) { mutableStateOf(environment.runtime) }
    // A runtime can't change under a start in progress; the choice comes back once the start settles.
    val showRuntime = environment.runtime.rootfs && environment.status != EnvironmentStatus.Starting
    val runtimeChanged = showRuntime && runtime != environment.runtime
    val stopsFirst = runtimeChanged && environment.status == EnvironmentStatus.Running

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.edit_environment)) },
        text = {
            // Scrolls when large text makes the options taller than the dialog.
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.environment_name)) },
                    singleLine = true,
                )
                AnimatedVisibility(
                    visible = showRuntime,
                    enter = fadeIn(tween(SHORT_UI_TRANSITION_MS)) + expandVertically(tween(SHORT_UI_TRANSITION_MS)),
                    exit = fadeOut(tween(SHORT_UI_TRANSITION_MS)) + shrinkVertically(tween(SHORT_UI_TRANSITION_MS)),
                ) {
                    Column {
                        Text(stringResource(R.string.runtime_method), style = MaterialTheme.typography.labelLarge)
                        RuntimeChoice(
                            selected = runtime,
                            onSelect = { runtime = it },
                            checks = checks,
                            declared = environment.declaredRuntimes,
                            onRequestRoot = onRequestRoot,
                        )
                    }
                }
            }
        },
        dismissButton = {
            ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
        confirmButton = {
            ActionTextButton(
                onClick = { onSave(name.trim().takeIf { it != previous }, runtime.takeIf { runtimeChanged }) },
                enabled = name.isNotBlank() && (name.trim() != previous || runtimeChanged),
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
