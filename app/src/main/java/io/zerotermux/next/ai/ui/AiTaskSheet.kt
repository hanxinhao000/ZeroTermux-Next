package io.zerotermux.next.ai.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import io.zerotermux.next.R
import io.zerotermux.next.common.SectionHeading
import io.zerotermux.next.common.facts
import io.zerotermux.next.common.plainText
import io.zerotermux.next.common.stringResource

/**
 * Gives the AI a task. Once started, the AI operates the terminal until the task is done or the
 * person stops it; the panel closes so the terminal is in view.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun AiTaskSheet(
    model: String,
    /** What each request carries besides the task; empty when only the task is sent. */
    includes: List<String>,
    onStart: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var task by rememberSaveable { mutableStateOf("") }
    fun start(text: String = task) {
        if (text.isNotBlank()) onStart(text.trim())
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.padding(start = 16.dp)) {
                SectionHeading(stringResource(R.string.ai_assistant), style = MaterialTheme.typography.titleMedium)
                Text(
                    facts(
                        model,
                        if (includes.isEmpty()) stringResource(R.string.ai_includes_nothing)
                        else stringResource(R.string.ai_includes, facts(*includes.toTypedArray())),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = task,
                    onValueChange = { task = it },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text(stringResource(R.string.ai_task_hint)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                    keyboardActions = KeyboardActions(onGo = { start() }),
                )
                Button(onClick = { start() }, enabled = task.isNotBlank(), elevation = null) {
                    Text(stringResource(R.string.ai_start))
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                // Examples of tasks it can carry out, so the first one needs no guessing.
                listOf(R.string.ai_example_install, R.string.ai_example_disk, R.string.ai_example_update).forEach { example ->
                    val text = stringResource(example)
                    // The label keeps its word joiners for wrapping; the task is sent as plain text.
                    AssistChip(onClick = { start(text.plainText()) }, label = { Text(text) })
                }
            }
        }
    }
}
