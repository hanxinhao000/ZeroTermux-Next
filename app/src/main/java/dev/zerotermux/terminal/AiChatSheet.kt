package dev.zerotermux.terminal

import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.heading
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.ai.AgentTurn
import dev.zerotermux.ai.AiChatState
import dev.zerotermux.ai.AiChatStatus
import dev.zerotermux.ai.AiUsage
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.AppIcon
import dev.zerotermux.common.INLINE_ICON_SIZE
import dev.zerotermux.common.INLINE_PROGRESS_SIZE
import dev.zerotermux.common.AppInfoRow
import dev.zerotermux.common.rowBleed
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import dev.zerotermux.common.StateSwap
import dev.zerotermux.common.SectionHeading
import dev.zerotermux.common.actionRow
import dev.zerotermux.common.facts
import dev.zerotermux.common.plainText
import dev.zerotermux.common.pluralStringResource
import dev.zerotermux.common.stringResource
import java.text.NumberFormat
import kotlinx.coroutines.launch
import dev.zerotermux.common.appBottomSheetInsets

/**
 * The session's AI conversation, opened from the AI button or by tapping the agent bar: what
 * the person said, what the AI said, the commands it ran and the marks where the conversation
 * was compacted or switched models. The bar above the extra keys is the same conversation
 * folded down to its current step.
 *
 * Before the first message it is the task panel it replaces: what each request carries and
 * three example tasks.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun AiChatSheet(
    /** The conversation so far; null before the session's first message. */
    chat: AiChatState?,
    agentState: AgentState,
    /** The settings' model, shown until the conversation names its own. */
    defaultModel: String,
    /** What each request carries besides the conversation. */
    includes: List<String>,
    /** The service's model list for the switcher; null hides the switcher. */
    loadModels: (suspend () -> List<String>)?,
    onSend: (String) -> Unit,
    onStop: () -> Unit,
    onAnswer: (run: Boolean) -> Unit,
    onSwitchModel: (String) -> Unit,
    /** Whether compaction would compress anything now; the button only shows while it would. */
    canCompact: Boolean,
    onCompact: () -> Unit,
    /** Opens the MCP settings, offered where people look at how long the conversation has grown. */
    onOpenMcp: () -> Unit,
    onDismiss: () -> Unit,
) {
    var draft by rememberSaveable { mutableStateOf("") }
    var showUsage by rememberSaveable { mutableStateOf(false) }
    val entries = chat?.entries.orEmpty()
    val status = chat?.status ?: AiChatStatus.Idle
    // A task in flight — the AI thinking, waiting for an answer or running a command — takes
    // no new message; the button turns into Stop instead.
    val busy = agentState is AgentState.Working || agentState is AgentState.Asking ||
        status != AiChatStatus.Idle
    fun send(text: String = draft) {
        if (text.isBlank() || busy) return
        onSend(text.trim())
        draft = ""
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        // Always fully open: a half-open sheet would push the message field off screen.
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        contentWindowInsets = appBottomSheetInsets,
    ) {
        Column(
            Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)
                .then(if (entries.isEmpty()) Modifier else Modifier.fillMaxHeight(0.85f)),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(Modifier.padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                // The title keeps its own width on one line; the model name takes what is left and
                // is cut, so a long name or a large font never squeezes the title into a column.
                Text(
                    stringResource(R.string.ai_assistant),
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.semantics { heading() }.padding(end = 8.dp),
                )
                ContextChip(chat) { showUsage = true }
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                    // Before the first message there is no conversation to switch; the model shows as text.
                    if (chat == null) {
                        Text(
                            defaultModel,
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    } else {
                        ModelButton(chat.model ?: defaultModel, loadModels, enabled = !busy, onSwitchModel)
                    }
                }
            }
            if (entries.isEmpty()) {
                Text(
                    stringResource(R.string.ai_includes, facts(*includes.toTypedArray())),
                    modifier = Modifier.padding(start = 16.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Conversation(entries, agentState, status, onAnswer, Modifier.weight(1f))
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    modifier = Modifier.weight(1f),
                    placeholder = {
                        Text(stringResource(if (entries.isEmpty()) R.string.ai_task_hint else R.string.ai_chat_hint))
                    },
                    maxLines = 4,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { send() }),
                )
                StateSwap(
                    targetState = busy,
                    contentAlignment = Alignment.CenterEnd,
                    label = "send or stop",
                ) { isBusy ->
                    if (isBusy) {
                        ActionTextButton(onClick = onStop, contentColor = MaterialTheme.colorScheme.error) {
                            Text(stringResource(R.string.ai_stop))
                        }
                    } else {
                        Button(onClick = { send() }, enabled = draft.isNotBlank(), elevation = null) {
                            Text(stringResource(if (entries.isEmpty()) R.string.ai_start else R.string.ai_chat_send))
                        }
                    }
                }
            }
            if (entries.isEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    // Examples of tasks it can carry out, so the first one needs no guessing.
                    listOf(R.string.ai_example_install, R.string.ai_example_disk, R.string.ai_example_update).forEach { example ->
                        val text = stringResource(example)
                        // The label keeps its word joiners for wrapping; the task is sent as plain text.
                        AssistChip(onClick = { send(text.plainText()) }, label = { Text(text) })
                    }
                }
            }
        }
    }

    if (showUsage && chat != null) {
        UsageDialog(
            chat = chat,
            canCompact = !busy && canCompact,
            onCompact = {
                showUsage = false
                onCompact()
            },
            onOpenMcp = {
                showUsage = false
                onOpenMcp()
            },
            onDismiss = { showUsage = false },
        )
    }
}

@Composable
private fun Conversation(
    entries: List<AgentTurn>,
    agentState: AgentState,
    status: AiChatStatus,
    onAnswer: (Boolean) -> Unit,
    modifier: Modifier,
) {
    val list = rememberLazyListState()
    val asking = agentState as? AgentState.Asking
    val outcome = outcomeLine(agentState, entries)
    val trailing = if (asking != null || outcome != null || status == AiChatStatus.Thinking || status == AiChatStatus.Compacting) 1 else 0
    // New entries and the confirmation card arrive at the bottom; keep them in view.
    LaunchedEffect(entries.size, trailing) {
        val last = entries.size + trailing - 1
        if (last >= 0) list.animateScrollToItem(last)
    }
    LazyColumn(modifier.fillMaxWidth(), state = list, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        itemsIndexed(entries) { _, entry ->
            Box(Modifier.animateItem()) { ChatEntry(entry) }
        }
        if (asking != null) {
            item(key = "asking") {
                Box(Modifier.animateItem()) { ConfirmCard(asking, onAnswer) }
            }
        } else if (outcome != null) {
            item(key = "outcome") {
                Text(
                    outcome.first,
                    modifier = Modifier.animateItem().padding(horizontal = 16.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (outcome.second) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                )
            }
        } else if (status == AiChatStatus.Thinking || status == AiChatStatus.Compacting) {
            item(key = "working") {
                Row(
                    Modifier.animateItem().padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(Modifier.size(INLINE_PROGRESS_SIZE), strokeWidth = 2.dp)
                    Text(
                        stringResource(if (status == AiChatStatus.Compacting) R.string.ai_compacting else R.string.ai_agent_thinking),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/**
 * How the last task ended, as the bar says it, with whether it reads as an error. A finished
 * task whose last entry is already the AI's own closing words adds nothing.
 */
@Composable
private fun outcomeLine(state: AgentState, entries: List<AgentTurn>): Pair<String, Boolean>? = when (state) {
    is AgentState.Finished -> {
        val last = entries.lastOrNull()
        if (last is AgentTurn.Ai && last.text.collectAsState().value.isNotBlank()) null
        else agentText(state.summary) to false
    }
    is AgentState.Failed -> stringResource(state.failure.label) to true
    AgentState.Stopped -> stringResource(R.string.ai_agent_stopped) to false
    AgentState.Ended -> stringResource(R.string.ai_agent_session_ended) to true
    AgentState.NotAtPrompt -> stringResource(R.string.ai_agent_not_at_prompt) to true
    else -> null
}

@Composable
private fun ChatEntry(entry: AgentTurn) {
    val colors = MaterialTheme.colorScheme
    when (entry) {
        is AgentTurn.Human -> Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
            Text(
                entry.text,
                modifier = Modifier.widthIn(max = 320.dp)
                    .background(colors.secondaryContainer, RoundedCornerShape(16.dp))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                color = colors.onSecondaryContainer,
            )
        }
        is AgentTurn.Ai -> {
            val text by entry.text.collectAsState()
            if (text.isNotBlank()) {
                Text(text, modifier = Modifier.padding(horizontal = 16.dp), color = colors.onSurface)
            }
        }
        is AgentTurn.Command -> CommandEntry(entry)
        is AgentTurn.Compacted -> MarkRow(stringResource(R.string.ai_compacted_mark))
        is AgentTurn.ModelSwitched -> MarkRow(stringResource(R.string.ai_model_switched, entry.model))
        is AgentTurn.Failed -> Text(
            stringResource(entry.failure.label),
            modifier = Modifier.padding(horizontal = 16.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = colors.error,
        )
    }
}

/** A command the AI ran, marked ✦ like in the terminal; its output folds open on a tap. */
@Composable
private fun CommandEntry(entry: AgentTurn.Command) {
    val colors = MaterialTheme.colorScheme
    var open by rememberSaveable { mutableStateOf(false) }
    val expandable = entry.ran && entry.output.isNotEmpty()
    Column(
        Modifier.fillMaxWidth()
            .background(colors.surfaceContainerHigh, RoundedCornerShape(12.dp))
            .then(if (expandable) Modifier.actionRow { open = !open } else Modifier)
            .padding(horizontal = 14.dp, vertical = 10.dp)
            .animateContentSize(tween(SHORT_UI_TRANSITION_MS)),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            "✦ $ ${commandWithVisibleControls(entry.step.command)}",
            style = TerminalTextStyle,
            color = colors.onSurface,
        )
        Text(
            when {
                !entry.ran -> stringResource(R.string.ai_command_skipped)
                entry.output.isEmpty() -> stringResource(R.string.ai_command_no_output)
                else -> pluralStringResource(R.plurals.ai_command_output_lines, entry.output.size, entry.output.size)
            },
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
        )
        if (open && expandable) {
            Text(entry.output.joinToString("\n"), style = TerminalTextStyle, color = colors.onSurfaceVariant)
        }
    }
}

/** The command waiting for the person's decision; Stop is the sheet's own button below, once per page. */
@Composable
private fun ConfirmCard(asking: AgentState.Asking, onAnswer: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth()
            .background(colors.surfaceContainerHigh, RoundedCornerShape(12.dp))
            .padding(start = 14.dp, end = 6.dp, top = 12.dp, bottom = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(stringResource(R.string.ai_agent_ask), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
        Text(agentText(asking.step.purpose), style = MaterialTheme.typography.bodyMedium, color = colors.onSurface)
        Text(
            "$ ${commandWithVisibleControls(asking.step.command)}",
            modifier = Modifier.fillMaxWidth().padding(end = 8.dp)
                .background(colors.surfaceContainerHighest, RoundedCornerShape(8.dp))
                .padding(horizontal = 12.dp, vertical = 10.dp),
            style = TerminalTextStyle,
            color = colors.onSurface,
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
            ActionTextButton(onClick = { onAnswer(false) }) { Text(stringResource(R.string.ai_skip)) }
            Button(onClick = { onAnswer(true) }, elevation = null, modifier = Modifier.padding(start = 8.dp)) {
                Text(stringResource(R.string.ai_run))
            }
        }
    }
}

/** A thin line with a note: where the conversation was compacted or switched models. */
@Composable
private fun MarkRow(text: String) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        HorizontalDivider(Modifier.weight(1f))
        Text(
            text,
            modifier = Modifier.padding(horizontal = 8.dp),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        HorizontalDivider(Modifier.weight(1f))
    }
}

/** Context used, as a percentage when the limit is known; absent until a reply reported usage. */
@Composable
private fun ContextChip(chat: AiChatState?, onClick: () -> Unit) {
    val used = chat?.contextUsedTokens ?: return
    val limit = chat.contextLimitTokens
    ActionTextButton(onClick = onClick, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(
            if (limit != null && limit > 0) {
                stringResource(R.string.ai_context_percent, (used * 100L / limit).toInt().coerceIn(0, 100))
            } else {
                stringResource(R.string.ai_context_tokens, tokens(used))
            },
            style = MaterialTheme.typography.labelLarge,
        )
    }
}

/** The conversation's model; a tap lists the service's models to switch to. */
@Composable
private fun ModelButton(
    model: String,
    loadModels: (suspend () -> List<String>)?,
    enabled: Boolean,
    onSwitchModel: (String) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    var models by remember { mutableStateOf<List<String>?>(null) }
    val scope = rememberCoroutineScope()
    Box {
        ActionTextButton(
            onClick = {
                open = true
                if (models == null && loadModels != null) scope.launch { models = loadModels() }
            },
            enabled = enabled && loadModels != null,
            modifier = Modifier.heightIn(min = 48.dp),
        ) {
            Text(model, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            AppIcon(R.drawable.ic_expand_more, modifier = Modifier.padding(start = 4.dp).size(INLINE_ICON_SIZE))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            val list = models
            if (list == null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.ai_models_loading)) },
                    onClick = {},
                    enabled = false,
                    leadingIcon = { CircularProgressIndicator(Modifier.size(INLINE_PROGRESS_SIZE), strokeWidth = 2.dp) },
                )
            } else {
                (listOf(model) + list.filter { it != model }).forEach { id ->
                    DropdownMenuItem(
                        text = { Text(id) },
                        onClick = {
                            open = false
                            if (id != model) onSwitchModel(id)
                        },
                        trailingIcon = if (id == model) {
                            { AppIcon(R.drawable.ic_check, modifier = Modifier.size(INLINE_ICON_SIZE)) }
                        } else null,
                    )
                }
            }
        }
    }
}

/**
 * The context in detail: used and limit, the latest request's counts, and compaction. The
 * conversation here lives only as long as its session, so the dialog also points to MCP, which
 * lets an AI client on a computer hold a long conversation and still work in ZeroTermux.
 */
@Composable
private fun UsageDialog(
    chat: AiChatState,
    canCompact: Boolean,
    onCompact: () -> Unit,
    onOpenMcp: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.ai_context_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                chat.contextUsedTokens?.let { UsageRow(stringResource(R.string.ai_context_used), stringResource(R.string.ai_tokens, tokens(it))) }
                chat.contextLimitTokens?.let { UsageRow(stringResource(R.string.ai_context_limit), stringResource(R.string.ai_tokens, tokens(it))) }
                chat.usage?.let { usage ->
                    UsageRow(stringResource(R.string.ai_context_last_request), lastRequest(usage))
                }
                Text(
                    stringResource(R.string.ai_long_conversation_mcp),
                    modifier = Modifier.padding(top = 8.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ActionTextButton(onClick = onOpenMcp, contentPadding = PaddingValues(vertical = 8.dp)) {
                    Text(stringResource(R.string.ai_open_mcp))
                }
            }
        },
        dismissButton = { ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) } },
        confirmButton = {
            if (canCompact) ActionTextButton(onClick = onCompact) { Text(stringResource(R.string.ai_compact)) }
        },
    )
}

@Composable
private fun UsageRow(label: String, value: String) {
    AppInfoRow(label = label, value = value, modifier = Modifier.rowBleed())
}

@Composable
private fun lastRequest(usage: AiUsage): String = facts(
    *listOfNotNull(
        stringResource(R.string.ai_usage_input, tokens(usage.inputTokens)),
        stringResource(R.string.ai_usage_output, tokens(usage.outputTokens)),
        usage.cacheReadTokens.takeIf { it > 0 }?.let { stringResource(R.string.ai_usage_cache_read, tokens(it)) },
        usage.cacheWriteTokens.takeIf { it > 0 }?.let { stringResource(R.string.ai_usage_cache_write, tokens(it)) },
    ).toTypedArray(),
)

private fun tokens(count: Int): String = NumberFormat.getIntegerInstance().format(count)
