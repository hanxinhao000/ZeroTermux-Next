package dev.zerotermux.terminal

import dev.zerotermux.plugins.DEFAULT_TERMINAL_FONT_SIZE
import androidx.compose.ui.semantics.selected
import dev.zerotermux.ai.AgentReply
import dev.zerotermux.ai.AgentTurn
import dev.zerotermux.ai.AiApproval
import dev.zerotermux.ai.ui.AiTaskSheet
import dev.zerotermux.common.pluralStringResource
import androidx.compose.ui.platform.LocalContext
import android.content.ClipboardManager
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import android.content.res.Configuration
import android.view.inputmethod.InputMethodManager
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
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.zerotermux.R
import dev.zerotermux.common.ActionIconButton
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.AppIcon
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import dev.zerotermux.common.SectionHeading
import dev.zerotermux.common.actionRow
import dev.zerotermux.common.actionSelection
import dev.zerotermux.common.facts
import dev.zerotermux.common.relativeTime
import dev.zerotermux.common.rememberNow
import dev.zerotermux.common.stringResource
import dev.zerotermux.plugins.PluginTerminalColors
import dev.zerotermux.plugins.TerminalPluginAction
import dev.zerotermux.plugins.ui.resolve
import org.connectbot.terminal.ImeShortcutInputMode
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope
import dev.zerotermux.ai.AiFailure
import androidx.compose.foundation.layout.PaddingValues

/** Terminal colors stay dark in both themes, as in Termux, so output reads the same everywhere. */
internal val TerminalBackground = Color(0xFF15161B)
internal val TerminalForeground = Color(0xFFE4E4EA)
internal val TerminalPrompt = Color(0xFF7FD493)
internal val TerminalDirectory = Color(0xFF8AB4F8)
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
    /** The session's process already exited; the tab stays readable but takes no input. */
    val ended: Boolean = false,
)

/** Termux's default extra keys, so existing `extra-keys` habits carry over; a plugin layout replaces them whole when one is selected. */
internal val ExtraKeyRows = listOf(
    listOf("ESC", "/", "-", "HOME", "↑", "END", "PGUP"),
    listOf("TAB", "CTRL", "ALT", "←", "↓", "→", "PGDN"),
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun TerminalScreen(
    title: String,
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
    /** The system id actually sent in requests, shown in the task sheet's "includes" line. */
    aiSystem: String? = null,
    /** Whether the assistant is on and has a connection; while false, no mark of the AI stays on screen. */
    aiEnabled: Boolean = false,
    /** False while a remote session is not connected: the screen stays readable but takes no input. */
    connected: Boolean = true,
    /** Shown under the terminal, such as an SSH session's connection state. */
    statusBar: @Composable () -> Unit = {},
    /** The extra-keys rows to draw; the built-in layout when the caller passes none. */
    extraKeyRows: List<List<String>> = ExtraKeyRows,
    /** The selected scheme's colors. */
    terminalColors: PluginTerminalColors = BuiltInSchemes.Dark,
    /** The terminal font size in sp, set on the Appearance page or by pinching the terminal. */
    fontSize: Int = DEFAULT_TERMINAL_FONT_SIZE,
    onFontSize: (Int) -> Unit = {},
    /** Plugin "More" menu entries that apply to this session's environment. */
    pluginActions: List<TerminalPluginAction> = emptyList(),
    /** Runs a plugin action: a script call or a panel, decided by the app layer. */
    onPluginAction: (TerminalPluginAction) -> Unit = {},
    /** Whether a plugin action's script is still running; running entries show progress and refuse re-entry. */
    pluginActionRunning: (TerminalPluginAction) -> Boolean = { false },
    /**
     * Reads the shells new sessions can start with, for the "Default shell" entry; null hides
     * the entry, for runtimes that start their own shell.
     */
    loadLoginShells: (suspend () -> LoginShellOptions)? = null,
    onSetLoginShell: suspend (String) -> Boolean = { false },
    /** Opens a problem report for a failed default-shell save; null hides the entry. */
    onReportLoginShell: (() -> Unit)? = null,
    /** Opens a problem report for an AI failure on the app's side; null hides the entry. */
    onReportAi: ((AiFailure) -> Unit)? = null,
    /**
     * Whether the environment holds a Termux terminal config, checked each time the menu
     * opens since the files can be written from inside the session; null for sessions
     * without one, such as SSH.
     */
    hasTermuxConfig: (suspend () -> Boolean)? = null,
    /** Shows the screen reader's review and input controls under the terminal. */
    accessibilityControls: Boolean = false,
    /** Applies the environment's Termux terminal config and reports what it did. */
    loadTermuxConfig: suspend () -> TermuxConfigReport = { TermuxConfigReport(null, null, emptyList(), emptyList()) },
) {
    val current = tabs.find { it.key == currentKey } ?: return
    // An ended session keeps its last screen but is as good as disconnected for input.
    val sessionConnected = connected && !current.ended
    var showAi by rememberSaveable { mutableStateOf(false) }
    var showSessions by rememberSaveable { mutableStateOf(false) }
    var showMenu by remember { mutableStateOf(false) }
    var showLoginShell by remember { mutableStateOf(false) }
    var termuxConfigPresent by remember { mutableStateOf(false) }
    var termuxConfigReport by remember { mutableStateOf<TermuxConfigReport?>(null) }
    val menuScope = rememberCoroutineScope()
    var keepScreenOn by rememberSaveable { mutableStateOf(false) }
    var confirmClose by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmCloseAi by rememberSaveable { mutableStateOf(false) }
    // Any layer over the terminal takes the screen reader's attention; output read meanwhile
    // would talk over it.
    val overlayOpen = showAi || showSessions || showMenu || showLoginShell ||
        termuxConfigReport != null || confirmClose != null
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
    // Each session's surface gets its own requester; the top-bar toggle focuses the current one.
    val focusRequests = remember { mutableMapOf<String, FocusRequester>() }
    val context = LocalContext.current
    // Per session, so switching sessions keeps what each one has on its command line and screen.
    val runtime = workspace.runtime(current.key)
    // One agent per session, created by its first task; before that there is nothing to show.
    val agent = workspace.existingAgent(current.key)
    val agentActive = agent?.active == true
    val agentState = agent?.state ?: AgentState.Idle
    // With the assistant switched off nothing of it stays on screen: no bar, no ✦, no waiting badges.
    val waitingBadges = if (aiEnabled) aiWaiting else emptySet()
    fun paste(key: String) {
        if (workspace.agentActive(key) || !sessionConnected) return
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val text = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
        if (!text.isNullOrEmpty()) workspace.runtime(key)?.emulator?.pasteText(text)
    }
    fun pressKey(label: String) {
        // Every extra key is input to the session, paging included: while the AI works the line
        // or the link is down, nothing the person presses may reach the transport.
        if (agentActive || !sessionConnected) return
        runtime?.pressExtraKey(label)
    }
    val imeVisible = WindowInsets.isImeVisible
    val view = LocalView.current
    // The keyboard is opened and closed through the window's input method manager: the Compose
    // keyboard controller does not reach the terminal's input view on older Android (10 kept it
    // as it was either way), and termlib's own show goes through window insets, which can run
    // before the input view is the served target — the keyboard then comes up with nothing to
    // type into. Every entry point funnels through these two calls instead.
    // Bumped by every hide so a show attempt still retrying cannot bring the keyboard back
    // after the session changed its mind — an agent starting or the link dropping mid-retry.
    val keyboardEpoch = remember { mutableStateOf(0) }
    fun hideKeyboard() {
        keyboardEpoch.value++
        context.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(view.windowToken, 0)
    }
    fun showKeyboard(key: String = current.key) {
        // The request lands the terminal's input view on Android focus synchronously; the IME
        // call itself waits a loop turn so the input method's own focus bookkeeping settles.
        // Entry paths fire while the window is still settling — a fresh session on Android 10
        // especially — where the focus request or the IME call can fail silently, so a failed
        // attempt gets a few more tries instead of leaving the keyboard down until the next tap.
        val epoch = keyboardEpoch.value
        fun attempt(retriesLeft: Int) {
            fun retry() {
                if (keyboardEpoch.value == epoch && retriesLeft > 0) {
                    view.postDelayed({ attempt(retriesLeft - 1) }, 60)
                }
            }
            val requester = focusRequests[key]
            if (requester == null || !requester.requestFocus()) {
                retry()
                return
            }
            view.post {
                val target = view.findFocus()
                val shown = target != null && target !== view &&
                    context.getSystemService(InputMethodManager::class.java).showSoftInput(target, 0)
                if (!shown) retry()
            }
        }
        attempt(4)
    }
    // The flag sits on the activity's shared view, so it is cleared on the way out; otherwise
    // the screen stayed on over every page after the terminal.
    DisposableEffect(view, keepScreenOn) {
        view.keepScreenOn = keepScreenOn
        onDispose { view.keepScreenOn = false }
    }
    // The terminal opened the keyboard for its own input view; the pages after it have no text
    // field to own it, so it stays up over them unless the terminal closes it on the way out.
    DisposableEffect(view) {
        onDispose { hideKeyboard() }
    }
    val configuration = LocalConfiguration.current
    // A connected physical keyboard replaces the extra keys row; the soft-keyboard toggle moves to the top bar.
    val hardwareKeyboard = configuration.keyboard == Configuration.KEYBOARD_QWERTY &&
        configuration.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO
    val landscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    // Wide screens have room for a tab strip, so sessions switch in one tap without the sheet.
    val wide = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() } >= 600.dp
    val inputEnabled = sessionConnected && !agentActive
    // The keyboard follows the session's input state: it opens when the session can take
    // input on a touch screen and closes when it cannot — the AI working the session or a
    // dropped link both pause typing — or when a hardware keyboard takes over. [runtime]
    // joins the keys so a session that attaches after the page appeared still gets its
    // keyboard, the way termlib's own show used to fire on the input view appearing.
    LaunchedEffect(current.key, runtime, inputEnabled, hardwareKeyboard) {
        if (inputEnabled && !hardwareKeyboard) showKeyboard() else hideKeyboard()
    }
    // Returning to the foreground does not always bring the keyboard back with the window;
    // ask for it again while the session can take input and no hardware keyboard is connected.
    LifecycleResumeEffect(current.key, runtime, inputEnabled, hardwareKeyboard) {
        val insets = ViewCompat.getRootWindowInsets(view)
        if (inputEnabled && !hardwareKeyboard && insets?.isVisible(WindowInsetsCompat.Type.ime()) != true) {
            showKeyboard()
        }
        onPauseOrDispose { }
    }
    val keyboardLabel = stringResource(if (imeVisible) R.string.hide_keyboard else R.string.show_keyboard)
    // The scheme recolors the terminal area and the keys row; the bars take the theme's colors,
    // which are the terminal's own when the Appearance page says the bars follow the terminal.
    val terminalBg = terminalColor(terminalColors.background)
    val terminalFg = terminalColor(terminalColors.foreground)
    fun toggleKeyboard() {
        if (agentActive || !sessionConnected) return
        if (imeVisible) hideKeyboard() else showKeyboard()
    }

    // The terminal takes the keyboard's final height as soon as the keyboard starts to move,
    // instead of following the animation: every intermediate height resized the terminal and
    // reflowed its whole screen, which showed as a flash. The keyboard then slides in below.
    Column(Modifier.fillMaxSize().background(terminalBg).windowInsetsPadding(WindowInsets.imeAnimationTarget)) {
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
                ActionIconButton(onClick = { paste(current.key) }) {
                    AppIcon(R.drawable.ic_paste, description = stringResource(R.string.paste))
                }
                Box {
                    ActionIconButton(onClick = {
                        // Checked before the menu opens, so the entry never pops in under the finger.
                        menuScope.launch {
                            termuxConfigPresent = hasTermuxConfig?.invoke() == true
                            showMenu = true
                        }
                    }) {
                        AppIcon(R.drawable.ic_more_vert, description = stringResource(R.string.more_options))
                    }
                    DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                        if (!agentActive) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.reset_terminal)) },
                                onClick = {
                                    showMenu = false
                                    runtime?.reset()
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.keep_screen_on)) },
                            trailingIcon = { Checkbox(checked = keepScreenOn, onCheckedChange = null) },
                            onClick = { keepScreenOn = !keepScreenOn },
                        )
                        // Compose mode buffers IME input at the cursor until Enter; it is the only
                        // way an IME can compose CJK text for the terminal. termlib calls it
                        // "compose mode"; the menu names what it does for the user.
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.ime_composition)) },
                            trailingIcon = {
                                Checkbox(
                                    checked = runtime?.composeController?.isComposeModeActive == true,
                                    onCheckedChange = null,
                                )
                            },
                            enabled = runtime?.composeController != null,
                            onClick = {
                                showMenu = false
                                runtime?.composeController?.let {
                                    it.toggleComposeMode()
                                    it.syncImeShortcutInputMode(ImeShortcutInputMode.FORCE_ASCII)
                                }
                            },
                        )
                        if (termuxConfigPresent) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.load_termux_config)) },
                                onClick = {
                                    showMenu = false
                                    menuScope.launch { termuxConfigReport = loadTermuxConfig() }
                                },
                            )
                        }
                        if (loadLoginShells != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.default_shell)) },
                                onClick = {
                                    showMenu = false
                                    showLoginShell = true
                                },
                            )
                        }
                        pluginActions.forEach { pluginAction ->
                            val running = pluginActionRunning(pluginAction)
                            DropdownMenuItem(
                                text = { Text(pluginAction.action.title.resolve()) },
                                enabled = !running,
                                trailingIcon = if (running) {
                                    {
                                        CircularProgressIndicator(
                                            Modifier.size(18.dp),
                                            strokeWidth = 2.dp,
                                        )
                                    }
                                } else {
                                    null
                                },
                                onClick = {
                                    showMenu = false
                                    onPluginAction(pluginAction)
                                },
                            )
                        }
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

        termuxConfigReport?.let { report ->
            TermuxConfigReportDialog(report, onDismiss = { termuxConfigReport = null })
        }
        if (showLoginShell && loadLoginShells != null) {
            LoginShellDialog(
                load = loadLoginShells,
                onSave = onSetLoginShell,
                onDismiss = { showLoginShell = false },
                onReport = onReportLoginShell?.let { report ->
                    {
                        showLoginShell = false
                        report()
                    }
                },
            )
        }

        AnimatedVisibility(visible = wide) {
            SessionTabStrip(tabs, current.key, waitingBadges, onSelect = onSelect, onNew = onNew, onClose = ::requestClose)
        }

        // Terminal area: the termlib surface draws the session's emulator; it owns gestures,
        // selection, scrollback and the IME, so no input handling is layered on top here.
        // Switching sessions crossfades the terminal area; the bars around it stay put.
        androidx.compose.animation.Crossfade(
            targetState = current.key,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            animationSpec = tween(SHORT_UI_TRANSITION_MS * 2),
            label = "session",
        ) { key ->
            val shownRuntime = workspace.runtime(key)
            if (shownRuntime == null) {
                Box(Modifier.fillMaxSize().background(terminalBg))
            } else {
                // While this session's AI works it, what the person types is paused; a dropped
                // connection keeps the screen but takes no input.
                val shownAgentActive = workspace.agentActive(key)
                val requester = remember(key) { FocusRequester() }
                DisposableEffect(key) {
                    onDispose { focusRequests.remove(key) }
                }
                SideEffect {
                    shownRuntime.userPaused = shownAgentActive
                    shownRuntime.connected = sessionConnected
                    focusRequests[key] = requester
                }
                TerminalSurface(
                    runtime = shownRuntime,
                    inputEnabled = sessionConnected && !shownAgentActive,
                    focusRequester = requester,
                    // A tap is the terminal's own request for input: the keyboard comes back
                    // even after it was dismissed, as long as the session can take input. A
                    // hardware keyboard keeps taps quiet — its soft-keyboard toggle is the
                    // top-bar button, same as before.
                    onTerminalTap = {
                        if (sessionConnected && !shownAgentActive && !hardwareKeyboard) showKeyboard(key)
                    },
                    onPasteRequest = { paste(key) },
                    terminalColors = terminalColors,
                    fontSize = fontSize,
                    onFontSize = onFontSize,
                    announce = !overlayOpen,
                    accessibilityControls = accessibilityControls,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        AnimatedVisibility(
            visible = !sessionConnected,
            enter = fadeIn(tween(SHORT_UI_TRANSITION_MS)) + expandVertically(tween(SHORT_UI_TRANSITION_MS)),
            exit = fadeOut(tween(SHORT_UI_TRANSITION_MS)) + shrinkVertically(tween(SHORT_UI_TRANSITION_MS)),
        ) {
            if (current.ended) {
                // The process is gone for good: say so where a connection bar would sit, with the
                // one thing left to do with the session. Nothing runs in it, so closing needs no ask.
                Surface(color = MaterialTheme.colorScheme.surface) {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 16.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            stringResource(R.string.session_ended),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                        )
                        ActionTextButton(onClick = { onClose(current.key) }) {
                            Text(stringResource(R.string.close_session))
                        }
                    }
                }
            } else {
                statusBar()
            }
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
                onReport = onReportAi,
            )
        }

        AnimatedVisibility(
            visible = !hardwareKeyboard,
            enter = fadeIn(tween(SHORT_UI_TRANSITION_MS)) + expandVertically(tween(SHORT_UI_TRANSITION_MS)),
            exit = fadeOut(tween(SHORT_UI_TRANSITION_MS)) + shrinkVertically(tween(SHORT_UI_TRANSITION_MS)),
        ) {
        // Landscape keeps every key on one row to leave the terminal as much height as possible.
        val rows = if (landscape) listOf(extraKeyRows.flatten()) else extraKeyRows
        Row(
            Modifier.fillMaxWidth().background(ExtraKeysBackground).navigationBarsPadding().height(46.dp * rows.size),
        ) {
            Column(Modifier.weight(1f).fillMaxHeight()) {
                rows.forEach { row ->
                    Row(Modifier.weight(1f).fillMaxWidth()) {
                        row.forEach { key ->
                            ExtraKey(
                                key,
                                active = (key == "CTRL" && runtime?.modifierManager?.ctrl == true) ||
                                    (key == "ALT" && runtime?.modifierManager?.alt == true),
                                onClick = { pressKey(key) },
                                color = terminalFg,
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
                    tint = terminalFg,
                )
            }
        }
        }
    }

    confirmClose?.let { key ->
        tabs.find { it.key == key }?.let { tab ->
            CloseSessionDialog(
                number = tab.number,
                running = tab.running,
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
                aiSystem.takeIf { aiSendsContext },
                current.directory.takeIf { aiSendsContext },
                outputLabel,
            ),
            onStart = { task ->
                showAi = false
                hideKeyboard()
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
                                    if (tab.ended) {
                                        Text(
                                            stringResource(R.string.session_ended),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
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

/** Asks before closing a session whose program is still running or that the AI is operating. */
@Composable
internal fun CloseSessionDialog(number: Int, running: String?, aiActive: Boolean, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.close_session_confirm, number)) },
        text = {
            Text(
                if (aiActive) stringResource(R.string.ai_close_session_body)
                else stringResource(R.string.close_session_running, running.orEmpty()),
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

@Composable
private fun ExtraKey(label: String, active: Boolean, onClick: () -> Unit, color: Color, modifier: Modifier) {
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
        Text(label, style = TerminalTextStyle.copy(fontSize = 12.sp), color = color, maxLines = 1)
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
                        Modifier.actionSelection(
                            selected = selected,
                            role = Role.Tab,
                            shape = androidx.compose.foundation.shape.CircleShape,
                            inset = PaddingValues(0.dp),
                        ) { onSelect(tab.key) }.padding(start = 16.dp),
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
                            facts(
                                stringResource(R.string.session_number, tab.number),
                                tab.directory,
                                stringResource(R.string.session_ended).takeIf { tab.ended },
                            ),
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
