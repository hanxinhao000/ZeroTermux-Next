package dev.zerotermux.terminal

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.ChoiceRow
import dev.zerotermux.common.stringResource
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.PaddingValues

/** The shells an environment's sessions can start with, and the one the next session uses. */
internal class LoginShellOptions(val shells: List<String>, val current: String?)

/**
 * Picks the shell new sessions of this environment start with. The list is read when the
 * dialog opens, since installing a shell inside the environment adds to it; open sessions
 * keep the shell they started with.
 */
@Composable
internal fun LoginShellDialog(
    load: suspend () -> LoginShellOptions,
    /** True when the environment took the choice. */
    onSave: suspend (String) -> Boolean,
    onDismiss: () -> Unit,
    /** Opens a problem report when saving failed; null hides the entry. */
    onReport: (() -> Unit)? = null,
) {
    var options by remember { mutableStateOf<LoginShellOptions?>(null) }
    var selected by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        val loaded = load()
        options = loaded
        selected = loaded.current
    }
    val loaded = options
    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(stringResource(R.string.default_shell)) },
        text = {
            AnimatedContent(loaded == null, label = "loginShellLoad") { loading ->
                if (loading || loaded == null) {
                    Box(Modifier.fillMaxWidth().padding(vertical = 16.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                } else if (loaded.shells.isEmpty()) {
                    Text(stringResource(R.string.default_shell_none))
                } else {
                    Column(
                        Modifier.verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(stringResource(R.string.default_shell_hint))
                        loaded.shells.forEach { shell ->
                            // The name is what people look for; the path tells apart the same shell
                            // listed twice, as /bin/bash and /usr/bin/bash on merged-/usr systems.
                            ChoiceRow(
                                label = shell.substringAfterLast('/'),
                                supporting = shell,
                                selected = shell == selected,
                                enabled = !saving,
                                onClick = {
                                    selected = shell
                                    failed = false
                                },
                            )
                        }
                        AnimatedVisibility(failed) {
                            Column {
                                Text(
                                    stringResource(R.string.default_shell_failed),
                                    color = MaterialTheme.colorScheme.error,
                                )
                                // The shell came from the environment's own list, so a failed write is not the person's doing.
                                onReport?.let { report ->
                                    ActionTextButton(onClick = report, contentPadding = PaddingValues(vertical = 12.dp)) {
                                        Text(stringResource(R.string.problem_report_entry))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        dismissButton = {
            ActionTextButton(enabled = !saving, onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
        confirmButton = {
            val choice = selected
            // Nothing to save until a different shell is picked; an empty list offers nothing.
            ActionTextButton(
                enabled = !saving && loaded != null && choice != null && choice != loaded.current,
                onClick = {
                    if (choice == null) return@ActionTextButton
                    saving = true
                    scope.launch {
                        if (onSave(choice)) {
                            onDismiss()
                        } else {
                            failed = true
                            saving = false
                        }
                    }
                },
            ) { Text(stringResource(R.string.save)) }
        },
    )
}
