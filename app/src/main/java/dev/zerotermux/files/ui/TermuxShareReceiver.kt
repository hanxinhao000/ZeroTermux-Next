package dev.zerotermux.files.ui

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.FieldSupportingText
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import dev.zerotermux.common.stringResource

/** What the share and view receiver shows. */
internal sealed interface TermuxShareScreen {
    /** The file's name is being read from its provider; nothing is drawn yet. */
    data object Preparing : TermuxShareScreen

    /** The received file's name, which the person may change before it is saved. */
    data class Naming(val name: String) : TermuxShareScreen

    data object Saving : TermuxShareScreen

    /** Something that stopped the receiver; [arguments] fill the message's format parameters. */
    data class Message(@StringRes val text: Int, val arguments: List<String> = emptyList()) : TermuxShareScreen
}

private fun nameAllowed(name: String): Boolean =
    name.isNotEmpty() && name != "." && name != ".." && '/' !in name && '\u0000' !in name

/**
 * The receiver's one dialog. A received file asks for its name and then either hands the file to
 * `termux-file-editor` ([onEdit]) or opens a session in `~/downloads` ([onOpenFolder]); the three
 * buttons wrap onto lines of their own when the text is large.
 */
@Composable
internal fun TermuxShareReceiver(
    screen: TermuxShareScreen,
    onEdit: (String) -> Unit,
    onOpenFolder: (String) -> Unit,
    onCancel: () -> Unit,
) {
    AnimatedContent(
        targetState = screen,
        transitionSpec = { fadeIn(tween(SHORT_UI_TRANSITION_MS)) togetherWith fadeOut(tween(SHORT_UI_TRANSITION_MS)) },
        contentKey = { it::class },
        label = "termux share",
    ) { shown ->
        when (shown) {
            TermuxShareScreen.Preparing -> Unit
            is TermuxShareScreen.Naming -> NamingDialog(shown.name, onEdit, onOpenFolder, onCancel)
            TermuxShareScreen.Saving -> SavingDialog()
            is TermuxShareScreen.Message -> AlertDialog(
                onDismissRequest = onCancel,
                text = { Text(stringResource(shown.text, *shown.arguments.toTypedArray())) },
                confirmButton = { ActionTextButton(onClick = onCancel) { Text(stringResource(R.string.close)) } },
            )
        }
    }
}

@Composable
private fun NamingDialog(
    initial: String,
    onEdit: (String) -> Unit,
    onOpenFolder: (String) -> Unit,
    onCancel: () -> Unit,
) {
    val stem = initial.lastIndexOf('.').takeIf { it > 0 } ?: initial.length
    var value by remember { mutableStateOf(TextFieldValue(initial, TextRange(0, stem))) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val name = value.text
    val valid = nameAllowed(name)
    BasicAlertDialog(onDismissRequest = onCancel) {
        Surface(shape = AlertDialogDefaults.shape, color = AlertDialogDefaults.containerColor, tonalElevation = AlertDialogDefaults.TonalElevation) {
            Column(Modifier.padding(24.dp)) {
                Text(stringResource(R.string.termux_share_title), style = MaterialTheme.typography.headlineSmall)
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it },
                    label = { Text(stringResource(R.string.termux_share_name)) },
                    singleLine = true,
                    isError = name.isNotEmpty() && !valid,
                    supportingText = if (name.isNotEmpty() && !valid) {
                        { FieldSupportingText(stringResource(R.string.files_name_invalid)) }
                    } else {
                        null
                    },
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { if (valid) onEdit(name) }),
                    modifier = Modifier.fillMaxWidth().padding(top = 16.dp).focusRequester(focus),
                )
                FlowRow(
                    Modifier.fillMaxWidth().padding(top = 24.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, androidx.compose.ui.Alignment.End),
                ) {
                    ActionTextButton(onClick = onCancel) { Text(stringResource(R.string.cancel)) }
                    ActionTextButton(enabled = valid, onClick = { onOpenFolder(name) }) {
                        Text(stringResource(R.string.termux_share_open_folder))
                    }
                    ActionTextButton(enabled = valid, onClick = { onEdit(name) }) {
                        Text(stringResource(R.string.termux_share_edit))
                    }
                }
            }
        }
    }
}

@Composable
private fun SavingDialog() {
    BasicAlertDialog(onDismissRequest = {}) {
        Surface(shape = AlertDialogDefaults.shape, color = AlertDialogDefaults.containerColor, tonalElevation = AlertDialogDefaults.TonalElevation) {
            Column(Modifier.padding(24.dp)) {
                Text(stringResource(R.string.termux_share_saving), style = MaterialTheme.typography.bodyLarge)
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 16.dp))
            }
        }
    }
}
