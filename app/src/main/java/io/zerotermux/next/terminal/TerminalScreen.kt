package io.zerotermux.next.terminal

import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.semantics.selected
import io.zerotermux.next.ai.AgentReply
import io.zerotermux.next.ai.AgentTurn
import io.zerotermux.next.ai.AiApproval
import io.zerotermux.next.ai.ui.AiTaskSheet
import io.zerotermux.next.common.pluralStringResource
import kotlinx.coroutines.launch
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.lazy.LazyListState
import android.content.ClipboardManager
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import android.content.res.Configuration
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.zerotermux.next.R
import io.zerotermux.next.common.ActionIconButton
import io.zerotermux.next.common.ActionTextButton
import io.zerotermux.next.common.AppIcon
import io.zerotermux.next.common.SHORT_UI_TRANSITION_MS
import io.zerotermux.next.common.SectionHeading
import io.zerotermux.next.common.actionRow
import io.zerotermux.next.common.actionSelection
import io.zerotermux.next.common.facts
import io.zerotermux.next.common.relativeTime
import io.zerotermux.next.common.rememberNow
import io.zerotermux.next.common.stringResource

/** Terminal colors stay dark in both themes, as in Termux, so output reads the same everywhere. */
internal val TerminalBackground = Color(0xFF15161B)
internal val TerminalForeground = Color(0xFFE4E4EA)
internal val TerminalDirectory = Color(0xFF8AB4F8)
private val TerminalPrompt = Color(0xFF7FD493)
internal val TerminalMuted = Color(0xFF9A9AA6)
internal val ExtraKeysBackground = Color(0xFF202128)
private val TerminalActiveKey = Color(0xFF3A3C48)
internal val TerminalTextStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 19.sp)

internal data class TerminalTab(
    val key: String,
    val number: Int,
    val directory: String,
    val lastCommand: String?,
    val lastActiveAt: Long,
    val running: String? = null,
)

/** Termux's default extra keys, so existing `extra-keys` habits carry over. */
private val ExtraKeyRows = listOf(
    listOf("ESC", "/", "-", "HOME", "↑", "END", "PGUP"),
    listOf("TAB", "CTRL", "ALT", "←", "↓", "→", "PGDN"),
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun TerminalScreen(
    title: String,
    user: String,
    host: String,
    leading: @Composable () -> Unit,
    tabs: List<TerminalTab>,
    currentKey: String,
    onBack: () -> Unit,
    onSelect: (String) -> Unit,
    onNew: () -> Unit,
    onClose: (String) -> Unit,
    /** Each session's command line and AI, held by the view model so they survive this page. */
    workspace: TerminalWorkspace,
    /** Sessions whose AI waits for the person's answer, badged for sessions other than the current one. */
    aiWaiting: Set<String> = emptySet(),
    /** The assistant's model name and how to ask it; null while AI is off or has no connection. */
    aiModel: String? = null,
    /** Asks the AI for the next step of a task; null while AI is off or has no connection. */
    aiNext: (suspend (task: String, history: List<AgentTurn>) -> AgentReply)? = null,
    aiApproval: AiApproval = AiApproval.ReadOnly,
    /** Whether requests carry the environment and folder (from the AI settings). */
    aiSendsContext: Boolean = false,
    /** Whether the assistant is on and has a connection; while false, no mark of the AI stays on screen. */
    aiEnabled: Boolean = false,
    /** False while a remote session is not connected: the screen stays readable but takes no input. */
    connected: Boolean = true,
    /** Shown under the terminal, such as an SSH session's connection state. */
    statusBar: @Composable () -> Unit = {},
) {
    val current = tabs.find { it.key == currentKey } ?: return
    var showAi by rememberSaveable { mutableStateOf(false) }
    var showSessions by rememberSaveable { mutableStateOf(false) }
    var showMenu by remember { mutableStateOf(false) }
    var keepScreenOn by rememberSaveable { mutableStateOf(false) }
    var confirmClose by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmCloseAi by rememberSaveable { mutableStateOf(false) }
    // Closing a session that still runs a program or has the AI operating ends that work, so ask first.
    fun requestClose(key: String) {
        when {
            workspace.agentActive(key) -> {
                confirmCloseAi = true
                confirmClose = key
            }
            tabs.find { it.key == key }?.running != null -> {
                confirmCloseAi = false
                confirmClose = key
            }
            else -> onClose(key)
        }
    }
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = remember { FocusRequester() }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Per session, so switching sessions keeps what each one has on its command line and screen.
    val listStates = remember { mutableMapOf<String, LazyListState>() }
    val input = workspace.input(current.key)
    // One agent per session, created by its first task; before that there is nothing to show.
    val agent = workspace.existingAgent(current.key)
    val agentActive = agent?.active == true
    val agentState = agent?.state ?: AgentState.Idle
    // With the assistant switched off nothing of it stays on screen: no bar, no ✦, no waiting badges.
    val waitingBadges = if (aiEnabled) aiWaiting else emptySet()
    fun paste() {
        if (agentActive || !connected) return
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val text = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
        if (!text.isNullOrEmpty()) input.paste(text)
    }
    fun pressKey(label: String) {
        if ((agentActive || !connected) && label != "PGUP" && label != "PGDN") return
        when (label) {
            "PGUP", "PGDN" -> listStates[current.key]?.let { state ->
                val page = state.layoutInfo.viewportSize.height.toFloat()
                scope.launch { state.animateScrollBy(if (label == "PGUP") -page else page) }
            }
            else -> input.key(label)
        }
    }
    val imeVisible = WindowInsets.isImeVisible
    val view = LocalView.current
    LaunchedEffect(keepScreenOn) { view.keepScreenOn = keepScreenOn }
    val configuration = LocalConfiguration.current
    // A connected physical keyboard replaces the extra keys row; the soft-keyboard toggle moves to the top bar.
    val hardwareKeyboard = configuration.keyboard == Configuration.KEYBOARD_QWERTY &&
        configuration.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO
    val landscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    // Wide screens have room for a tab strip, so sessions switch in one tap without the sheet.
    val wide = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() } >= 600.dp
    val keyboardLabel = stringResource(if (imeVisible) R.string.hide_keyboard else R.string.show_keyboard)
    fun toggleKeyboard() {
        if (imeVisible) {
            keyboard?.hide()
        } else {
            focus.requestFocus()
            keyboard?.show()
        }
    }

    Column(Modifier.fillMaxSize().background(TerminalBackground).imePadding()) {
        Surface(color = MaterialTheme.colorScheme.surface) {
            Row(
                Modifier.fillMaxWidth().statusBarsPadding().heightIn(min = 64.dp).padding(end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ActionIconButton(onClick = onBack, modifier = Modifier.padding(start = 4.dp)) {
                    AppIcon(R.drawable.ic_back, description = stringResource(R.string.back))
                }
                Box(Modifier.padding(end = 12.dp)) { leading() }
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        facts(stringResource(R.string.session_number, current.number), current.directory),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                val switchLabel = pluralStringResource(R.plurals.switch_session, tabs.size, tabs.size)
                if (hardwareKeyboard) {
                    ActionIconButton(onClick = ::toggleKeyboard) {
                        AppIcon(if (imeVisible) R.drawable.ic_keyboard_hide else R.drawable.ic_keyboard, description = keyboardLabel)
                    }
                }
                if (!wide) ActionIconButton(onClick = { showSessions = true }) {
                    // The count sits inside the tab outline, in the icon's own color, so it does not read as a notification.
                    Box(contentAlignment = Alignment.Center) {
                        AppIcon(R.drawable.ic_tab_outline, description = switchLabel)
                        // Font padding trimmed and no offset, so the digit sits in the exact centre of the tab outline.
                        Text(
                            tabs.size.toString(),
                            style = MaterialTheme.typography.labelSmall.copy(
                                platformStyle = PlatformTextStyle(includeFontPadding = false),
                                lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.Both),
                            ),
                        )
                        // A session in the background waiting on the AI gets a dot on the switch button. The bars and
                        // sheet around the terminal follow the theme, so the mark uses the theme color, not the terminal one.
                        if (tabs.any { it.key != current.key && it.key in waitingBadges }) {
                            Box(Modifier.align(Alignment.TopEnd).size(8.dp).background(MaterialTheme.colorScheme.primary, CircleShape))
                        }
                    }
                }
                if (aiNext != null) {
                    ActionIconButton(onClick = { showAi = true }, enabled = !agentActive) {
                        AppIcon(R.drawable.ic_ai, description = stringResource(R.string.ai_assistant))
                    }
                }
                ActionIconButton(onClick = ::paste) {
                    AppIcon(R.drawable.ic_paste, description = stringResource(R.string.paste))
                }
                Box {
                    ActionIconButton(onClick = { showMenu = true }) {
                        AppIcon(R.drawable.ic_more_vert, description = stringResource(R.string.more_options))
                    }
                    DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                        if (!agentActive) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.reset_terminal)) },
                                onClick = {
                                    showMenu = false
                                    input.reset()
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.keep_screen_on)) },
                            trailingIcon = { Checkbox(checked = keepScreenOn, onCheckedChange = null) },
                            onClick = { keepScreenOn = !keepScreenOn },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.close_session), color = MaterialTheme.colorScheme.error) },
                            onClick = {
                                showMenu = false
                                requestClose(current.key)
                            },
                        )
                    }
                }
            }
        }

        AnimatedVisibility(visible = wide) {
            SessionTabStrip(tabs, current.key, waitingBadges, onSelect = onSelect, onNew = onNew, onClose = ::requestClose)
        }

        // Terminal area: plain text with native selection; no gestures are taken over here.
        // Switching sessions crossfades the terminal area; the bars around it stay put.
        // A tap on the terminal brings up the keyboard, as in Termux; long-press still selects text.
        androidx.compose.animation.Crossfade(
            targetState = current.key,
            modifier = Modifier.weight(1f).fillMaxWidth().pointerInput(Unit) {
                detectTapGestures(onTap = {
                    focus.requestFocus()
                    keyboard?.show()
                })
            },
            animationSpec = tween(SHORT_UI_TRANSITION_MS * 2),
            label = "session",
        ) { key ->
        val shown = tabs.find { it.key == key } ?: current
        val shownInput = workspace.input(key)
        val lines = transcript(shown, user, host, shownInput, aiEnabled)
        val listState = listStates.getOrPut(key) { LazyListState() }
        LaunchedEffect(key, lines.size, shownInput.line.text) { listState.scrollToItem(lines.lastIndex.coerceAtLeast(0)) }
        SelectionContainer(Modifier.fillMaxSize()) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().padding(horizontal = 10.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 10.dp),
            ) {
                items(lines) { line -> TerminalLine(line) }
            }
        }
        }
        val inputLabel = stringResource(R.string.terminal_input)
        BasicTextField(
            value = input.line,
            onValueChange = input::edit,
            // While the AI operates the session, what the person types would interleave with its commands.
            readOnly = agentActive || !connected,
            modifier = Modifier.size(1.dp).focusRequester(focus).semantics { contentDescription = inputLabel },
            // Like Termux: an ASCII keyboard without suggestions, so keys go straight to the command line.
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Ascii,
                autoCorrectEnabled = false,
                imeAction = ImeAction.Go,
            ),
            keyboardActions = KeyboardActions(onGo = { input.enter() }),
            singleLine = true,
        )

        AnimatedVisibility(
            visible = !connected,
            enter = fadeIn(tween(SHORT_UI_TRANSITION_MS)) + expandVertically(tween(SHORT_UI_TRANSITION_MS)),
            exit = fadeOut(tween(SHORT_UI_TRANSITION_MS)) + shrinkVertically(tween(SHORT_UI_TRANSITION_MS)),
        ) {
            statusBar()
        }

        AnimatedVisibility(
            visible = aiEnabled && agentState != AgentState.Idle,
            enter = fadeIn(tween(SHORT_UI_TRANSITION_MS)) + expandVertically(tween(SHORT_UI_TRANSITION_MS)),
            exit = fadeOut(tween(SHORT_UI_TRANSITION_MS)) + shrinkVertically(tween(SHORT_UI_TRANSITION_MS)),
        ) {
            AgentBar(
                state = agentState,
                onStop = { agent?.stop() },
                onAnswer = { agent?.answer(it) },
                onDismiss = { agent?.dismiss() },
            )
        }

        AnimatedVisibility(
            visible = !hardwareKeyboard,
            enter = fadeIn(tween(SHORT_UI_TRANSITION_MS)) + expandVertically(tween(SHORT_UI_TRANSITION_MS)),
            exit = fadeOut(tween(SHORT_UI_TRANSITION_MS)) + shrinkVertically(tween(SHORT_UI_TRANSITION_MS)),
        ) {
        // Landscape keeps every key on one row to leave the terminal as much height as possible.
        val rows = if (landscape) listOf(ExtraKeyRows.flatten()) else ExtraKeyRows
        Row(
            Modifier.fillMaxWidth().background(ExtraKeysBackground).navigationBarsPadding().height(46.dp * rows.size),
        ) {
            Column(Modifier.weight(1f).fillMaxHeight()) {
                rows.forEach { row ->
                    Row(Modifier.weight(1f).fillMaxWidth()) {
                        row.forEach { key ->
                            ExtraKey(
                                key,
                                active = (key == "CTRL" && input.ctrl) || (key == "ALT" && input.alt),
                                onClick = { pressKey(key) },
                                modifier = Modifier.weight(1f).fillMaxHeight(),
                            )
                        }
                    }
                }
            }
            Box(
                Modifier.width(56.dp).fillMaxHeight()
                    .actionRow(onClickLabel = keyboardLabel, onClick = ::toggleKeyboard)
                    .semantics { contentDescription = keyboardLabel },
                contentAlignment = Alignment.Center,
            ) {
                androidx.compose.material3.Icon(
                    androidx.compose.ui.res.painterResource(
                        if (imeVisible) R.drawable.ic_keyboard_hide else R.drawable.ic_keyboard,
                    ),
                    contentDescription = null,
                    tint = TerminalForeground,
                )
            }
        }
        }
    }

    confirmClose?.let { key ->
        tabs.find { it.key == key }?.let { tab ->
            CloseSessionDialog(
                tab = tab,
                aiActive = confirmCloseAi,
                onDismiss = { confirmClose = null },
                onConfirm = {
                    confirmClose = null
                    onClose(key)
                },
            )
        }
    }
    if (showAi && aiNext != null && aiModel != null) {
        val next = aiNext
        val outputLabel = stringResource(R.string.ai_command_output)
        AiTaskSheet(
            model = aiModel,
            includes = listOfNotNull(
                title.takeIf { aiSendsContext },
                current.directory.takeIf { aiSendsContext },
                outputLabel,
            ),
            onStart = { task ->
                showAi = false
                keyboard?.hide()
                workspace.start(current.key, task, next, aiApproval)
            },
            onDismiss = { showAi = false },
        )
    }

    if (showSessions) {
        val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        val now = rememberNow()
        ModalBottomSheet(onDismissRequest = { showSessions = false }, sheetState = state) {
            Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    SectionHeading(
                        stringResource(R.string.sessions_in, title),
                        modifier = Modifier.weight(1f).padding(start = 16.dp),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    ActionTextButton(onClick = {
                        showSessions = false
                        onNew()
                    }) {
                        AppIcon(R.drawable.ic_add, modifier = Modifier.padding(end = 4.dp).size(18.dp))
                        Text(stringResource(R.string.new_session))
                    }
                }
                tabs.forEach { tab ->
                    val selected = tab.key == current.key
                    ListItem(
                        modifier = Modifier.actionSelection(selected = selected, role = Role.Tab) {
                            showSessions = false
                            onSelect(tab.key)
                        },
                        headlineContent = {
                            Text(facts(stringResource(R.string.session_number, tab.number), relativeTime(tab.lastActiveAt, now)))
                        },
                        supportingContent = {
                            // The current session already shows its ask in the bar above the input.
                            if (tab.key != current.key && tab.key in waitingBadges) {
                                Text(
                                    stringResource(R.string.ai_waiting_confirmation),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            } else {
                                Column {
                                    Text(tab.directory, style = TerminalTextStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    tab.lastCommand?.let {
                                        Text("$ $it", style = TerminalTextStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        },
                        leadingContent = {
                            Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                                if (selected) AppIcon(R.drawable.ic_check)
                            }
                        },
                        trailingContent = {
                            ActionIconButton(onClick = { requestClose(tab.key) }) {
                                AppIcon(R.drawable.ic_close, description = stringResource(R.string.close_session))
                            }
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    )
                }
            }
        }
    }
}

@Composable
private fun CloseSessionDialog(tab: TerminalTab, aiActive: Boolean, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.close_session_confirm, tab.number)) },
        text = {
            Text(
                if (aiActive) stringResource(R.string.ai_close_session_body)
                else stringResource(R.string.close_session_running, tab.running.orEmpty()),
            )
        },
        dismissButton = { ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
        confirmButton = {
            ActionTextButton(onClick = onConfirm, contentColor = MaterialTheme.colorScheme.error) {
                Text(stringResource(R.string.close_session))
            }
        },
    )
}

private sealed interface Line {
    /** [cursor]: where the cursor sits in [command] on the line being typed; null on finished lines. */
    data class Prompt(
        val user: String,
        val host: String,
        val directory: String,
        val command: String,
        val cursor: Int? = null,
        val byAi: Boolean = false,
    ) : Line
    data class Output(val text: String, val muted: Boolean = false) : Line
}

@Composable
private fun TerminalLine(line: Line) {
    when (line) {
        is Line.Prompt -> Text(
            buildAnnotated(line),
            style = TerminalTextStyle,
        )
        is Line.Output -> Text(
            line.text,
            style = TerminalTextStyle,
            color = if (line.muted) TerminalMuted else TerminalForeground,
        )
    }
}

private fun buildAnnotated(line: Line.Prompt) = androidx.compose.ui.text.buildAnnotatedString {
    pushStyle(androidx.compose.ui.text.SpanStyle(color = TerminalPrompt))
    append("${line.user}@${line.host}")
    pop()
    pushStyle(androidx.compose.ui.text.SpanStyle(color = TerminalForeground))
    append(":")
    pop()
    pushStyle(androidx.compose.ui.text.SpanStyle(color = TerminalDirectory))
    append(line.directory)
    pop()
    pushStyle(androidx.compose.ui.text.SpanStyle(color = TerminalForeground))
    append("$ ")
    if (line.byAi) {
        pushStyle(androidx.compose.ui.text.SpanStyle(color = TerminalAi))
        append("✦ ")
        pop()
    }
    val cursor = line.cursor
    if (cursor == null) {
        append(line.command)
    } else {
        append(line.command.substring(0, cursor))
        if (cursor < line.command.length) {
            // The character under the cursor is drawn inverted, like a block cursor.
            pushStyle(androidx.compose.ui.text.SpanStyle(color = TerminalBackground, background = TerminalForeground))
            append(line.command[cursor])
            pop()
            append(line.command.substring(cursor + 1))
        } else {
            append("█")
        }
    }
    pop()
}

/** Sample output for the prototype; the real terminal view replaces this when the runtime core lands. */
private fun transcript(tab: TerminalTab, user: String, host: String, input: TerminalInput, aiEnabled: Boolean): List<Line> = buildList {
    if (!input.cleared) addAll(sampleTranscript(tab, user, host))
    input.entered.forEach { entry ->
        // The record keeps that the AI ran the command; only the mark follows the switch.
        add(Line.Prompt(user, host, tab.directory, if (entry.cancelled) "${entry.command}^C" else entry.command, byAi = entry.byAi && aiEnabled))
        entry.output.forEach { add(Line.Output(it)) }
    }
    add(Line.Prompt(user, host, tab.directory, input.line.text, input.line.selection.start))
}

private fun sampleTranscript(tab: TerminalTab, user: String, host: String): List<Line> = buildList {
    when (tab.lastCommand) {
        "./gradlew assembleDebug" -> {
            add(Line.Prompt(user, host, tab.directory, "git status --short"))
            add(Line.Output(" M app/src/main/java/io/zerotermux/next/EnvironmentHome.kt"))
            add(Line.Output("?? app/src/main/java/io/zerotermux/next/TerminalScreen.kt"))
            add(Line.Prompt(user, host, tab.directory, "./gradlew assembleDebug"))
            add(Line.Output("> Task :app:compileDebugKotlin", muted = true))
            add(Line.Output("> Task :app:dexBuilderDebug", muted = true))
            add(Line.Output("> Task :app:packageDebug", muted = true))
            add(Line.Output(""))
            add(Line.Output("BUILD SUCCESSFUL in 41s"))
            add(Line.Output("34 actionable tasks: 9 executed, 25 up-to-date"))
        }
        "htop" -> {
            add(Line.Prompt(user, host, tab.directory, "htop"))
            add(Line.Output("  CPU[||||        12.4%]   Tasks: 38, 61 thr; 1 running"))
            add(Line.Output("  Mem[|||||   1.21G/3.80G]   Load average: 0.31 0.22 0.18"))
            add(Line.Output("  Swp[          0K/1.00G]   Uptime: 00:42:07"))
            add(Line.Output(""))
            add(Line.Output("    PID USER      CPU% MEM%  Command", muted = true))
            add(Line.Output("   1342 dev        8.1  6.3  java -Xmx2g org.gradle.launcher.daemon"))
            add(Line.Output("    912 dev        1.2  0.4  htop"))
        }
        null -> Unit
        else -> add(Line.Prompt(user, host, tab.directory, tab.lastCommand))
    }
}

@Composable
private fun ExtraKey(label: String, active: Boolean, onClick: () -> Unit, modifier: Modifier) {
    // Screen readers get the key's full name; arrows and abbreviations read poorly on their own.
    val spoken = when (label) {
        "↑" -> stringResource(R.string.key_up)
        "↓" -> stringResource(R.string.key_down)
        "←" -> stringResource(R.string.key_left)
        "→" -> stringResource(R.string.key_right)
        "PGUP" -> stringResource(R.string.key_page_up)
        "PGDN" -> stringResource(R.string.key_page_down)
        "/" -> stringResource(R.string.key_slash)
        "-" -> stringResource(R.string.key_minus)
        else -> label
    }
    Box(
        // Ctrl and Alt stay held for the next key, as in Termux, and show it.
        modifier.background(if (active) TerminalActiveKey else Color.Transparent).actionRow(onClick = onClick).clearAndSetSemantics {
            role = Role.Button
            contentDescription = spoken
            if (label == "CTRL" || label == "ALT") selected = active
        },
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = TerminalTextStyle.copy(fontSize = 12.sp), color = TerminalForeground, maxLines = 1)
    }
}

/** Session tabs for wide screens: one tap to switch, a close button on each tab and a new-session button at the end. */
@Composable
private fun SessionTabStrip(
    tabs: List<TerminalTab>,
    currentKey: String,
    aiWaiting: Set<String>,
    onSelect: (String) -> Unit,
    onNew: () -> Unit,
    onClose: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(color = colors.surface) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            tabs.forEach { tab ->
                val selected = tab.key == currentKey
                val fill by androidx.compose.animation.animateColorAsState(
                    if (selected) colors.secondaryContainer else colors.secondaryContainer.copy(alpha = 0f),
                    tween(SHORT_UI_TRANSITION_MS), label = "tab fill",
                )
                Surface(shape = androidx.compose.foundation.shape.CircleShape, color = fill) {
                    Row(
                        Modifier.actionSelection(selected, Role.Tab) { onSelect(tab.key) }.padding(start = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // The current tab's ask already shows in the bar above the input.
                        if (tab.key != currentKey && tab.key in aiWaiting) {
                            Icon(
                                painterResource(R.drawable.ic_ai),
                                contentDescription = stringResource(R.string.ai_waiting_confirmation),
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(end = 6.dp).size(14.dp),
                            )
                        }
                        Text(
                            facts(stringResource(R.string.session_number, tab.number), tab.directory),
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1,
                        )
                        ActionIconButton(onClick = { onClose(tab.key) }) {
                            AppIcon(R.drawable.ic_close, modifier = Modifier.size(18.dp), description = stringResource(R.string.close_session))
                        }
                    }
                }
            }
            ActionIconButton(onClick = onNew) {
                AppIcon(R.drawable.ic_add, description = stringResource(R.string.new_session))
            }
        }
    }
}
