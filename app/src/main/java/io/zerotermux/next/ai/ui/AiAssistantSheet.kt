package io.zerotermux.next.ai.ui

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import io.zerotermux.next.R
import io.zerotermux.next.ai.AiSuggestion
import io.zerotermux.next.common.ActionIconButton
import io.zerotermux.next.common.ActionTextButton
import io.zerotermux.next.common.AppIcon
import io.zerotermux.next.common.SHORT_UI_TRANSITION_MS
import io.zerotermux.next.common.SectionHeading
import io.zerotermux.next.common.facts
import io.zerotermux.next.common.plainText
import io.zerotermux.next.common.stringResource
import io.zerotermux.next.terminal.TerminalBackground
import io.zerotermux.next.terminal.TerminalForeground
import io.zerotermux.next.terminal.TerminalTextStyle
import kotlinx.coroutines.launch

private sealed interface AssistantState {
    data object Idle : AssistantState
    data object Thinking : AssistantState
    data class Answered(val suggestion: AiSuggestion) : AssistantState
}

/**
 * Asks the assistant in plain words and gets a command back. The command is only placed on the
 * command line; the person reads it and presses Enter, so nothing runs without them.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun AiAssistantSheet(
    model: String,
    /** What each request carries besides the typed text; empty when only the text is sent. */
    includes: List<String>,
    ask: suspend (String) -> AiSuggestion,
    onUseCommand: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var request by rememberSaveable { mutableStateOf("") }
    var state by remember { mutableStateOf<AssistantState>(AssistantState.Idle) }
    fun send(text: String = request) {
        if (text.isBlank() || state == AssistantState.Thinking) return
        request = text
        state = AssistantState.Thinking
        scope.launch { state = AssistantState.Answered(ask(text.trim())) }
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.padding(start = 16.dp)) {
                SectionHeading(stringResource(R.string.ai_assistant), style = MaterialTheme.typography.titleMedium)
                Text(model, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    if (includes.isEmpty()) stringResource(R.string.ai_includes_nothing)
                    else stringResource(R.string.ai_includes, facts(*includes.toTypedArray())),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = request,
                    onValueChange = { request = it },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text(stringResource(R.string.ai_request_hint)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { send() }),
                )
                ActionIconButton(
                    onClick = { send() },
                    enabled = request.isNotBlank() && state != AssistantState.Thinking,
                ) {
                    AppIcon(R.drawable.ic_send, description = stringResource(R.string.ai_send))
                }
            }
            AnimatedContent(
                targetState = state,
                transitionSpec = { fadeIn(tween(SHORT_UI_TRANSITION_MS)) togetherWith fadeOut(tween(SHORT_UI_TRANSITION_MS)) },
                label = "assistant answer",
            ) { shown ->
                when (shown) {
                    AssistantState.Idle -> FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        // Examples of what it understands, so the first request needs no guessing.
                        listOf(R.string.ai_example_disk, R.string.ai_example_install, R.string.ai_example_update).forEach { example ->
                            val text = stringResource(example)
                            // The label keeps its word joiners for wrapping; the request is sent as plain text.
                            AssistChip(onClick = { send(text.plainText()) }, label = { Text(text) })
                        }
                    }
                    AssistantState.Thinking -> Row(
                        Modifier.heightIn(min = 48.dp).padding(start = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.5.dp)
                        Text(stringResource(R.string.ai_thinking), style = MaterialTheme.typography.bodyMedium)
                    }
                    is AssistantState.Answered -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val suggestion = shown.suggestion
                        val command = suggestion.command
                        if (command != null) {
                            Surface(shape = RoundedCornerShape(12.dp), color = TerminalBackground) {
                                SelectionContainer {
                                    Text(
                                        "$ $command",
                                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                                        style = TerminalTextStyle,
                                        color = TerminalForeground,
                                    )
                                }
                            }
                        }
                        Text(
                            stringResource(suggestion.explanation, *suggestion.explanationArgs.toTypedArray()),
                            modifier = Modifier.padding(horizontal = 4.dp),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        if (command != null) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                ActionTextButton(onClick = {
                                    context.getSystemService(ClipboardManager::class.java)
                                        .setPrimaryClip(ClipData.newPlainText(command, command))
                                }) { Text(stringResource(R.string.ai_copy)) }
                                Button(
                                    onClick = { onUseCommand(command) },
                                    elevation = null,
                                    modifier = Modifier.padding(start = 8.dp),
                                ) { Text(stringResource(R.string.ai_use_command)) }
                            }
                        }
                    }
                }
            }
        }
    }
}
