package dev.zerotermux.terminal

import dev.zerotermux.runtime.TermuxBackKey
import dev.zerotermux.runtime.TermuxProperties
import dev.zerotermux.runtime.TermuxVolumeKeys
import dev.zerotermux.plugins.DEFAULT_TERMINAL_FONT_SIZE
import androidx.compose.ui.semantics.selected
import dev.zerotermux.ai.AgentReply
import dev.zerotermux.ai.AgentTurn
import dev.zerotermux.ai.AiChatStatus
import dev.zerotermux.ai.AiApproval
import dev.zerotermux.common.pluralStringResource
import androidx.compose.ui.platform.LocalContext
import android.content.ClipboardManager
import android.view.HapticFeedbackConstants
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import android.content.res.Configuration
import android.view.inputmethod.InputMethodManager
import kotlinx.coroutines.delay
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.input.pointer.PointerEventPass
import dev.zerotermux.common.appBottomSheetInsets
import kotlinx.coroutines.flow.collectLatest
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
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
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.window.PopupProperties
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import android.view.InputDevice
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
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
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.zIndex
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import dev.zerotermux.R
import dev.zerotermux.common.ActionIconButton
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.AppIcon
import dev.zerotermux.common.INLINE_ICON_SIZE
import dev.zerotermux.common.INLINE_PROGRESS_SIZE
import dev.zerotermux.common.TRAILING_ICON_SIZE
import dev.zerotermux.common.Reveal
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.runtime.key
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import dev.zerotermux.common.PressShape
import dev.zerotermux.common.SectionHeading
import dev.zerotermux.common.actionRepeatableRow
import dev.zerotermux.common.actionRow
import dev.zerotermux.common.actionSelection
import dev.zerotermux.common.facts
import dev.zerotermux.common.keepTogether
import dev.zerotermux.common.relativeTime
import dev.zerotermux.common.rememberCopyConfirmation
import dev.zerotermux.common.rememberNow
import dev.zerotermux.common.stringResource
import android.util.Log
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import dev.zerotermux.common.CrashGuarded
import dev.zerotermux.common.GuardKind
import dev.zerotermux.common.withCrashGuard
import dev.zerotermux.plugins.TERMINAL_FONT_SIZES
import dev.zerotermux.plugins.TerminalAction
import dev.zerotermux.plugins.layout.TerminalBinding
import dev.zerotermux.plugins.layout.PluginDecoration
import dev.zerotermux.plugins.layout.TerminalInteraction
import dev.zerotermux.plugins.layout.TerminalLayoutKey
import dev.zerotermux.plugins.layout.TerminalLayoutState
import dev.zerotermux.plugins.layout.ToolbarEntry
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PluginTerminalColors
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.region.SessionPluginMarks
import dev.zerotermux.plugins.ExtraKeySpec
import dev.zerotermux.plugins.PluginExtraKey
import dev.zerotermux.plugins.TerminalPluginAction
import dev.zerotermux.plugins.TerminalPluginStatus
import dev.zerotermux.plugins.ui.PluginSourceLine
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

/** Derives a subtle contrasting background for the extra-keys strip from any terminal background color. */
internal fun extraKeysBackgroundFor(terminalBackground: Color): Color = if (terminalBackground.luminance() > 0.5f) {
    lerp(terminalBackground, Color.Black, 0.07f)
} else {
    lerp(terminalBackground, Color.White, 0.06f)
}

/** Derives the held CTRL/ALT highlight color from the active terminal foreground. */
internal fun extraKeyActiveFor(terminalForeground: Color): Color = terminalForeground.copy(alpha = 0.18f)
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

/** The app's own extra keys; a written `extra-keys` or a plugin layout replaces them whole. */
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
    /** Opens the AI conversation as the page appears, for an AI session picked on the sessions page. */
    openAiOnStart: Boolean = false,
    /** Called once the conversation was opened for [openAiOnStart], so it happens only on arrival. */
    onAiOpened: () -> Unit = {},
    /** Opens the MCP settings page. */
    onOpenMcp: () -> Unit,
    /**
     * The program [key]'s session is running right now, read fresh rather than from the
     * sampled [TerminalTab.running]; null at an idle prompt. Asked only when a close
     * would otherwise need no confirmation, so a task started moments ago is not missed.
     */
    sessionRunningProgram: suspend (String) -> String? = { null },
    /** Each session's command line and AI, held by the view model so they survive this page. */
    workspace: TerminalWorkspace,
    /** Sessions whose AI waits for the person's answer, badged for sessions other than the current one. */
    aiWaiting: Set<String> = emptySet(),
    /** The assistant's model name and how to ask it; null while AI is off or has no connection. */
    aiModel: String? = null,
    /** Asks the AI for the next step of a task; null while AI is off or has no connection. */
    aiNext: (suspend (task: String, history: List<AgentTurn>) -> AgentReply)? = null,
    /** The service's model list for the conversation's model switcher; null hides the switcher. */
    aiLoadModels: (suspend () -> List<String>)? = null,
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
    /** The extra-keys rows to draw: a selected plugin layout, else the `extra-keys` property. */
    extraKeyRows: List<List<TermuxExtraKey>>,
    /** The terminal properties the bar reads: all-caps labels and the toolbar height. */
    termuxProperties: TermuxProperties = TermuxProperties(),
    /** The selected scheme's colors. */
    terminalColors: PluginTerminalColors = BuiltInSchemes.Dark,
    /** The terminal font size in sp, set on the Appearance page or by pinching the terminal. */
    fontSize: Int = DEFAULT_TERMINAL_FONT_SIZE,
    onFontSize: (Int) -> Unit = {},
    /** Whether terminal BEL triggers a light haptic tick; toggled on the Appearance page. */
    bellVibrate: Boolean = true,
    /** Whether pressing terminal extra keys triggers a light haptic tap; toggled on the Appearance page. */
    keyVibrate: Boolean = true,
    /** Whether optional terminal gesture mode (swipe up/down for arrows, double-tap for Tab) is enabled. */
    gestureMode: Boolean = false,
    /** Plugin "More" menu entries that apply to this session's environment. */
    pluginActions: List<TerminalPluginAction> = emptyList(),
    /** Runs a plugin action: a script call or a panel, decided by the app layer. */
    onPluginAction: (TerminalPluginAction) -> Unit = {},
    /** Whether a plugin action's script is still running; running entries show progress and refuse re-entry. */
    pluginActionRunning: (TerminalPluginAction) -> Boolean = { false },
    /** Keys plugins append after the selected layout; text keys are typed, the rest go to [onPluginKey]. */
    pluginKeys: List<PluginExtraKey> = emptyList(),
    /** Runs a script or page key; the app layer starts it like a menu entry. */
    onPluginKey: (PluginExtraKey) -> Unit = {},
    /** Whether a script key's run is still going; the key shows progress and refuses a second press. */
    pluginKeyRunning: (PluginExtraKey) -> Boolean = { false },
    /** Status lines this session's plugins publish, shown under the top bar. */
    pluginStatuses: List<TerminalPluginStatus> = emptyList(),
    /** Whether a status names something to open; only such rows react to a tap. */
    pluginStatusOpens: (TerminalPluginStatus) -> Boolean = { false },
    onPluginStatus: (TerminalPluginStatus) -> Unit = {},
    /** The plugins that change or read this session; the mark on top shows while any does. */
    sessionMarks: SessionPluginMarks = SessionPluginMarks(),
    pluginNames: Map<String, LocalizedText> = emptyMap(),
    /** Pauses or resumes one plugin in this session only. */
    onPauseInSession: (String) -> Unit = {},
    onResumeInSession: (String) -> Unit = {},
    /** Opens the record of a call a plugin changed, with its before and after. */
    onOpenPluginCall: (RegionId, String) -> Unit = { _, _ -> },
    /** What stopped this session from opening, when a plugin did; replaces "Session ended". */
    blockedOpen: String? = null,
    /** Opens the session again after a plugin blocked it; null when nothing can be retried. */
    onRetryOpen: (() -> Unit)? = null,
    /** Opens a problem report for an AI failure on the app's side; null hides the entry. */
    onReportAi: ((AiFailure) -> Unit)? = null,
    /** Shows the screen reader's review and input controls under the terminal. */
    accessibilityControls: Boolean = false,
    /** The workspace's layout tree; the terminal as it has always looked unless a layout replaces it. */
    layout: TerminalLayoutNode = DefaultTerminalLayout,
    /** The plugin layout the person picked, checked and in effect here; null draws [layout]. */
    pluginLayout: TerminalLayoutState.Applied? = null,
    /** Drawing [pluginLayout] failed in the app's own code; the app puts the default back. */
    onLayoutDrawFailed: (TerminalLayoutKey, String) -> Unit = { _, _ -> },
    /** Draws a plugin layout's page node in place, filled by the page's script or program. */
    pluginPage: @Composable (pluginId: String, page: String, sessionKey: String, modifier: Modifier) -> Unit = { _, _, _, _ -> },
    /** The plugins' gesture, key and toolbar changes; [TerminalInteraction.None] keeps the defaults. */
    interaction: TerminalInteraction = TerminalInteraction.None,
    /** Runs a plugin item's run-action or open-page action; the app layer resolves its target. */
    onPluginTerminalAction: (pluginId: String, action: TerminalAction) -> Unit = { _, _ -> },
    /** Whether a double tap hides the top bar (Settings, Terminal); off keeps the double tap selecting a word. */
    doubleTapHidesBar: Boolean = false,
    /** The one-time tips already shown; see [TIP_HIDE_BAR] and [TIP_SHOW_BAR]. */
    shownTips: Set<String> = emptySet(),
    /** Records that a tip was shown, so it never appears again. */
    onTipShown: (String) -> Unit = {},
) {
    val current = tabs.find { it.key == currentKey } ?: return
    // An ended session keeps its last screen but is as good as disconnected for input.
    val sessionConnected = connected && !current.ended
    var showAi by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(openAiOnStart) {
        if (openAiOnStart) {
            showAi = true
            onAiOpened()
        }
    }
    var showSessions by rememberSaveable { mutableStateOf(false) }
    var showMenu by remember { mutableStateOf(false) }
    var showPlugins by rememberSaveable { mutableStateOf(false) }
    // The sheet follows the mark: it cannot stay open for a session no plugin acts on any more.
    LaunchedEffect(sessionMarks.visible) { if (!sessionMarks.visible) showPlugins = false }
    var keepScreenOn by rememberSaveable { mutableStateOf(false) }
    var confirmClose by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmCloseAi by rememberSaveable { mutableStateOf(false) }
    var confirmCloseRunning by rememberSaveable { mutableStateOf<String?>(null) }
    var closeChecking by remember { mutableStateOf(false) }
    val closeScope = rememberCoroutineScope()
    // Any layer over the terminal takes the screen reader's attention; output read meanwhile
    // would talk over it.
    val overlayOpen = showAi || showSessions || showMenu || confirmClose != null
    // The top bar and the tab strip fold away on a double tap, giving the terminal their height.
    // Saved with the page, so a rotation or a return from the background keeps it; leaving the
    // page drops it with the rest of the page's state.
    var chromeHidden by rememberSaveable { mutableStateOf(false) }
    val screenReader by rememberTouchExploration()
    var tip by remember { mutableStateOf<String?>(null) }
    // The tips teach the gesture a screen reader does not get; its users have the custom action.
    val tipsAllowed = !screenReader && doubleTapHidesBar
    // Turning the setting off puts a folded bar back at once.
    LaunchedEffect(doubleTapHidesBar) { if (!doubleTapHidesBar) chromeHidden = false }
    val hideBarTip = stringResource(if (gestureMode) R.string.terminal_tip_hide_bar_gesture else R.string.terminal_tip_hide_bar)
    val showBarTip = stringResource(if (gestureMode) R.string.terminal_tip_show_bar_gesture else R.string.terminal_tip_show_bar)
    val tipMessage = if (tip == TIP_SHOW_BAR) showBarTip else hideBarTip
    val currentShownTips by rememberUpdatedState(shownTips)
    LaunchedEffect(tip) {
        if (tip != null) {
            delay(TIP_VISIBLE_MS)
            tip = null
        }
    }
    fun toggleChrome() {
        tip = null
        chromeHidden = !chromeHidden
    }
    // Closing a session that still runs a program or has the AI operating ends that work, so ask first.
    // The sample behind tab.running can lag a task started moments ago; a session it still
    // reads idle gets one fresh answer from the backend before closing without asking.
    fun requestClose(key: String) {
        val tab = tabs.find { it.key == key }
        when {
            workspace.agentActive(key) -> {
                confirmCloseAi = true
                confirmCloseRunning = null
                confirmClose = key
            }
            tab?.running != null -> {
                confirmCloseAi = false
                confirmCloseRunning = tab.running
                confirmClose = key
            }
            closeChecking -> Unit
            else -> {
                closeChecking = true
                closeScope.launch {
                    try {
                        val running = sessionRunningProgram(key)
                        if (running != null) {
                            confirmCloseAi = false
                            confirmCloseRunning = running
                            confirmClose = key
                        } else {
                            onClose(key)
                        }
                    } finally {
                        closeChecking = false
                    }
                }
            }
        }
    }
    // Each session's surface gets its own requester; the top-bar toggle focuses the current one.
    val focusRequests = remember { mutableMapOf<String, FocusRequester>() }
    // The session views move with the terminal node: a layout change that puts it elsewhere keeps
    // each session's termlib surface and its screen reader nodes, instead of building new ones.
    val terminalViews = remember {
        movableContentOf { modifier: Modifier, views: @Composable (Modifier) -> Unit -> views(modifier) }
    }
    val layoutMotion = remember { TerminalLayoutMotion() }
    val context = LocalContext.current
    val clipboard = rememberCopyConfirmation(context)
    // Per session, so switching sessions keeps what each one has on its command line and screen.
    val runtime = workspace.runtime(current.key, terminalColors)
    // Termux's `fullscreen`: the system bars stay away while this page is shown and come back with a swipe.
    val fullscreen = TermuxViewRules.fullscreen(workspace.termuxViewOf(current.key)?.properties)
    val pageView = LocalView.current
    DisposableEffect(fullscreen, pageView) {
        val window = (context as? android.app.Activity)?.window
        val controller = window?.let { WindowInsetsControllerCompat(it, pageView) }
        if (fullscreen && controller != null) {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        }
        onDispose { if (fullscreen) controller?.show(WindowInsetsCompat.Type.systemBars()) }
    }
    // First terminal ever opened: say how to fold the bar away, once the screen is up.
    LaunchedEffect(tipsAllowed, runtime != null) {
        if (tipsAllowed && runtime != null && TIP_HIDE_BAR !in currentShownTips && !chromeHidden) {
            delay(TIP_VISIBLE_MS / 4)
            tip = TIP_HIDE_BAR
            onTipShown(TIP_HIDE_BAR)
        }
    }
    // First time the bar is folded away: say how to bring it back.
    LaunchedEffect(chromeHidden, tipsAllowed) {
        if (chromeHidden && tipsAllowed && TIP_SHOW_BAR !in currentShownTips) {
            tip = TIP_SHOW_BAR
            onTipShown(TIP_SHOW_BAR)
        }
    }
    // One agent per session, created by its first task; before that there is nothing to show.
    val agent = workspace.existingAgent(current.key)
    val agentActive = agent?.active == true
    val agentState = agent?.state ?: AgentState.Idle
    val chat = agent?.chatState?.collectAsState()?.value
    // Typing pauses only while the AI's own command is typed and runs; between its turns the
    // person can use the terminal as usual.
    val commandRunning = chat?.status == AiChatStatus.RunningCommand
    // With the assistant switched off nothing of it stays on screen: no bar, no ✦, no waiting badges.
    val waitingBadges = if (aiEnabled) aiWaiting else emptySet()
    fun paste(key: String) {
        if (workspace.chatState(key)?.value?.status == AiChatStatus.RunningCommand || !sessionConnected) return
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val text = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
        if (!text.isNullOrEmpty()) workspace.runtime(key)?.emulator?.pasteText(text)
    }
    val imeVisible = WindowInsets.isImeVisible
    val view = LocalView.current
    val density = LocalDensity.current
    // Decouple the heavy terminal surface from per-frame IME animation heights:
    // - While the keyboard slides UP, hold the terminal height steady and suspend vterm resizes so
    //   zero per-frame Canvas relayouts or SIGWINCH reflows stutter the synchronized IME animation;
    //   resize once when the keyboard settles at its final height.
    // - When hiding the keyboard (explicitly or via the system IME button), expand the terminal
    //   immediately up front so the receding keyboard and extra keys bar reveal the full-height
    //   terminal underneath like a curtain without leaving TUI footers stranded mid-screen.
    val imeInsets = WindowInsets.ime
    val imeTargetInsets = WindowInsets.imeAnimationTarget
    var terminalImeBottomPx by remember { mutableIntStateOf(imeTargetInsets.getBottom(density)) }
    var imeShowing by remember { mutableStateOf(false) }
    var imeHiding by remember { mutableStateOf(false) }
    LaunchedEffect(density) {
        var prevImePx = imeInsets.getBottom(density)
        snapshotFlow {
            Triple(imeInsets.getBottom(density), imeTargetInsets.getBottom(density), imeHiding)
        }.collectLatest { (imePx, targetPx, hiding) ->
            val descending = targetPx < imePx || imePx < prevImePx
            prevImePx = imePx
            when {
                targetPx > imePx -> {
                    imeHiding = false
                    imeShowing = true
                    // Safety valve if an OEM interrupts the IME animation without matching targetPx.
                    delay(500L)
                    imeShowing = false
                    terminalImeBottomPx = imePx
                }
                descending -> {
                    imeShowing = false
                    terminalImeBottomPx = targetPx
                    if (imePx == 0) imeHiding = false
                }
                hiding -> {
                    imeShowing = false
                    terminalImeBottomPx = 0
                    if (imePx == 0) {
                        imeHiding = false
                    } else {
                        delay(450L)
                        imeHiding = false
                        terminalImeBottomPx = imePx
                    }
                }
                else -> {
                    imeShowing = false
                    terminalImeBottomPx = imePx
                }
            }
        }
    }
    // A plugin may keep the keyboard down as the terminal opens (terminal.keyboard@1); the
    // first tap or toggle asks for it as usual.
    var keyboardHeld by rememberSaveable { mutableStateOf(!interaction.showKeyboardOnOpen) }
    // Bumped by every hide so a show attempt still retrying cannot bring the keyboard back
    // after the session changed its mind — an agent starting or the link dropping mid-retry.
    val keyboardEpoch = remember { mutableStateOf(0) }
    fun hideKeyboard() {
        keyboardEpoch.value++
        imeShowing = false
        imeHiding = true
        terminalImeBottomPx = 0
        // Clear AndroidView input focus together with the IME so the system's IME back controller
        // does not stay armed and swallow the next Back press after the keyboard is already down.
        view.findFocus()?.takeIf { it !== view }?.clearFocus()
        val window = (context as? android.app.Activity)?.window
        if (window != null) {
            WindowInsetsControllerCompat(window, view).hide(WindowInsetsCompat.Type.ime())
        } else {
            context.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(view.windowToken, 0)
        }
    }
    fun showKeyboard(key: String = current.key) {
        keyboardHeld = false
        // Bump epoch so any prior retry chain stops instead of racing this request.
        val epoch = ++keyboardEpoch.value
        imeHiding = false
        fun attempt(retriesLeft: Int) {
            if (keyboardEpoch.value != epoch) return
            if (ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime()) == true) return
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
                if (keyboardEpoch.value != epoch) return@post
                if (ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime()) == true) return@post
                val target = view.findFocus()
                val shown = target != null && target !== view &&
                    context.getSystemService(InputMethodManager::class.java).showSoftInput(target, 0)
                if (!shown) retry()
            }
        }
        // Span the full page transition (400 ms) plus theme recomposition so returning from
        // Appearance after switching colors never drops the keyboard mid-transition.
        attempt(10)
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
    val windowSize = LocalWindowInfo.current.containerSize
    val containerWidthDp = with(density) { windowSize.width.toDp() }
    val containerHeightDp = with(density) { windowSize.height.toDp() }
    // Compact phone landscape embeds SessionTabStrip right inside the single 44dp top bar so
    // tabs stay expanded without sacrificing a second row of vertical terminal space.
    val compactLandscape = landscape && containerHeightDp < 600.dp
    val showTabStrip = containerWidthDp >= 600.dp && !compactLandscape
    // Always handle Back inside the terminal page in one deterministic step: close open menu,
    // hide visible keyboard, or leave the terminal page immediately on the first press.
    BackHandler(enabled = true) {
        val imeOpen = ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime()) ?: imeVisible
        when {
            showMenu -> showMenu = false
            // back-key=escape: Back reaches the terminal as Escape and does not leave the page, as in Termux.
            termuxProperties.backKey == TermuxBackKey.Escape -> if (!commandRunning && sessionConnected) runtime?.pressExtraKeys(listOf("ESC"))
            imeOpen -> hideKeyboard()
            else -> onBack()
        }
    }
    val inputEnabled = sessionConnected && !commandRunning
    // Hide the IME immediately whenever typing is disabled (AI taking over, link dropped, or a
    // hardware keyboard connected). Initial show and foreground restore are handled directly by
    // termlib's ImeInputView once attached, sized and window-focused, avoiding racing requests.
    LaunchedEffect(current.key, runtime, inputEnabled, hardwareKeyboard) {
        if (!inputEnabled || hardwareKeyboard) hideKeyboard()
    }
    val keyboardLabel = stringResource(if (imeVisible) R.string.hide_keyboard else R.string.show_keyboard)
    // The scheme recolors the terminal area and the keys row; the bars take the theme's colors,
    // which are the terminal's own when the Appearance page says the bars follow the terminal.
    val terminalBg = terminalColor(terminalColors.background)
    val terminalFg = terminalColor(terminalColors.foreground)
    val extraKeysBg = extraKeysBackgroundFor(terminalBg)
    val extraKeyActiveBg = extraKeyActiveFor(terminalFg)
    fun toggleKeyboard() {
        if (commandRunning || !sessionConnected) return
        if (keyVibrate) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        if (imeVisible) hideKeyboard() else showKeyboard()
    }

    // Every key the bar or a hardware shortcut sends is input to the session, paging included: while
    // the AI works the line or the link is down, nothing the person presses may reach the transport.
    fun sendKeys(names: List<String>) {
        if (names.isEmpty() || commandRunning || !sessionConnected) return
        if (keyVibrate) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        runtime?.pressExtraKeys(names)
    }

    // A key or macro runs in order. An app key (KEYBOARD, DRAWER, PASTE) runs where it stands, and
    // the input keys around it go to the session as runs of their own.
    fun pressKey(key: TermuxExtraKey) {
        val input = mutableListOf<String>()
        for (name in key.keys) {
            if (name in AppExtraKeys) {
                sendKeys(input.toList())
                input.clear()
                when (name) {
                    "KEYBOARD" -> toggleKeyboard()
                    "DRAWER" -> showSessions = true
                    "PASTE" -> paste(current.key)
                    // SCROLL (toggle the auto scroll) needs termlib support that is not in place yet.
                }
            } else {
                input += name
            }
        }
        sendKeys(input.toList())
    }

    fun switchSession(step: Int) {
        val ordered = tabs.sortedBy { it.number }
        val index = ordered.indexOfFirst { it.key == current.key }
        val next = ordered.getOrNull(Math.floorMod(index + step, ordered.size))
        if (next != null && next.key != current.key) onSelect(next.key)
    }

    // The volume-down key held acts as Ctrl for the key pressed with it (termux-app's virtual volume
    // keys). A full external keyboard keeps its own volume keys.
    var volumeCtrlHeld by remember { mutableStateOf(false) }
    // The hardware keys the app answers itself: the virtual volume key, then Ctrl+Alt shortcuts and the
    // shortcut.* keys unless the file turns shortcuts off. Anything else goes on to the terminal.
    fun handleHardwareKey(event: KeyEvent): Boolean {
        val native = event.nativeKeyEvent
        val externalKeyboard = native.device?.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC
        if (event.key == Key.VolumeDown && "volume-keys" in termuxProperties.explicitKeys &&
            termuxProperties.volumeKeys == TermuxVolumeKeys.Virtual && !externalKeyboard) {
            volumeCtrlHeld = event.type == KeyEventType.KeyDown
            return true
        }
        if (event.type != KeyEventType.KeyDown) return false
        // The unmodified character, as termux-app reads it for its shortcuts.
        val character = native.getUnicodeChar(0).toChar()
        if (volumeCtrlHeld && character >= ' ') {
            sendKeys(listOf(SessionModifierManager.CTRL, character.toString()))
            return true
        }
        // shortcut.* only answers when the file wrote it: an unwritten key is null here.
        if (termuxProperties.disableHardwareKeyboardShortcuts) return false
        if (event.isCtrlPressed) {
            val code = character.lowercaseChar().code
            when {
                code == termuxProperties.shortcutCreateSession -> onNew()
                code == termuxProperties.shortcutNextSession -> switchSession(1)
                code == termuxProperties.shortcutPreviousSession -> switchSession(-1)
            }
        }
        return false
    }
    // A plugin's gesture, key or toolbar item: only the host's fixed actions (spec 6.5).
    fun runBinding(binding: TerminalBinding) {
        when (val action = binding.action ?: return) {
            is TerminalAction.SendText -> if (!commandRunning && sessionConnected) runtime?.sendTyped(action.text)
            is TerminalAction.HostCommand -> when (action.command) {
                "paste" -> paste(current.key)
                "new-session" -> onNew()
                "switch-session" -> switchSession(1)
                "toggle-keyboard" -> toggleKeyboard()
                "font-larger" -> onFontSize((fontSize + 1).coerceIn(TERMINAL_FONT_SIZES))
                "font-smaller" -> onFontSize((fontSize - 1).coerceIn(TERMINAL_FONT_SIZES))
            }
            is TerminalAction.RunAction, is TerminalAction.OpenPage -> onPluginTerminalAction(binding.pluginId, action)
        }
    }
    val onKey: (KeyEvent) -> Boolean = { event ->
        val binding = if (interaction.keys.isEmpty()) null else event.bindingName()?.let(interaction.keys::get)
        // Both halves of a bound press are the binding's, so the terminal sees neither.
        if (binding != null && event.type == KeyEventType.KeyDown) runBinding(binding)
        binding != null || handleHardwareKey(event)
    }

    // Plugin keys follow the layout in manifest order. Portrait puts them on rows of their own,
    // as wide as the layout's widest row, so a long list never squeezes the layout's keys;
    // landscape has one row anyway.
    val pluginCells = pluginKeys.map { key ->
        when (val spec = key.spec) {
            is ExtraKeySpec.Text -> ExtraCell(spec.text)
            is ExtraKeySpec.Script -> ExtraCell(spec.label?.resolve().orEmpty(), key, spec.icon?.drawableRes, key.plugin.manifest.name.resolve())
            is ExtraKeySpec.Page -> ExtraCell(spec.label?.resolve().orEmpty(), key, spec.icon?.drawableRes, key.plugin.manifest.name.resolve())
        }
    }
    val layoutCells = extraKeyRows.map { row -> row.map { ExtraCell(it.display, extra = it) } }
    val extraRows = if (landscape) {
        listOf(layoutCells.flatten() + pluginCells)
    } else {
        val widest = maxOf(extraKeyRows.maxOfOrNull { it.size } ?: 0, 4)
        val rowCount = (pluginCells.size + widest - 1) / widest
        // Equal rows, so a short last row does not stretch its keys across the screen.
        layoutCells + if (rowCount == 0) emptyList() else pluginCells.chunked((pluginCells.size + rowCount - 1) / rowCount)
    }
    // terminal-toolbar-height scales each row, as Termux's toolbar does.
    val extraKeyRowHeight = 46.dp * termuxProperties.terminalToolbarHeight
    val extraKeysHeightDp = if (hardwareKeyboard) 0.dp else extraKeyRowHeight * extraRows.size
    // A plugin layout becomes the page's own tree; a fault in that step is the app's, so the
    // default terminal stands in and the app hears why (spec 6.3, rule 3).
    val pluginTree = remember(pluginLayout, landscape) {
        pluginLayout?.let { applied ->
            try {
                withCrashGuard(applied.key.pluginId, GuardKind.Layout) {
                    PluginTreeResult(applied.layout.toPageTree(applied.key.pluginId, landscape), null)
                }
            } catch (e: IllegalStateException) {
                PluginTreeResult(null, e.message ?: e.javaClass.name)
            }
        }
    }
    pluginTree?.failure?.let { failure ->
        val failedKey = checkNotNull(pluginLayout).key
        LaunchedEffect(failedKey, failure) { onLayoutDrawFailed(failedKey, failure) }
    }
    val baseLayout = pluginTree?.tree ?: layout
    val layoutPlugin = pluginLayout?.key?.pluginId?.takeIf { pluginTree?.tree != null }
    val dock = TerminalDock(
        heldImeBottomPx = terminalImeBottomPx,
        keysShown = !hardwareKeyboard,
        keysHeight = extraKeysHeightDp,
        keysBackground = extraKeysBg,
        sessionKey = current.key,
        topBarUnderStatusBar = layoutPlugin == null && !sessionMarks.visible,
    )
    // The tabs under the top bar replace its sessions button only when the layout has them, so a
    // layout without them keeps switching sessions reachable.
    val tabStripShown = showTabStrip && baseLayout.leaves().any { it is TerminalLayoutNode.SessionTabs }

    // Folding the chrome is the layout's own fold of the top bar and the tab strip, so it shares
    // the renderer's transition and its single resize when the fold settles.
    val shownLayout = if (chromeHidden) baseLayout.withChromeHidden() else baseLayout
    // A plugin layout keeps the status bar clear wherever it puts the top bar; the strip takes
    // the bars' color, which the status bar icons are drawn for.
    val layoutModifier = Modifier.then(
        if (layoutPlugin != null) Modifier.background(MaterialTheme.colorScheme.surface).statusBarsPadding() else Modifier,
    ).background(terminalBg)
    // Under the mark, which covers the status bar, no layout reserves it again.
    val markedModifier = Modifier
        .then(if (sessionMarks.visible) Modifier.consumeWindowInsets(WindowInsets.statusBars) else Modifier)
        .then(layoutModifier)

    Box(Modifier.fillMaxSize()) {
    // The plugin mark sits above the layout, drawn by the app, so no layout can leave it out. It
    // covers the status bar, so the layout below keeps no strip of it.
    Column(Modifier.fillMaxSize()) {
    SessionPluginMarkBar(
        marks = sessionMarks,
        names = pluginNames,
        showingOriginal = runtime?.showingOriginal == true,
        onOpen = { showPlugins = true },
        onShowChanged = { runtime?.showingOriginal = false },
    )
    GuardedLayout(layoutPlugin, shownLayout) {
    TerminalLayout(shownLayout, dock, layoutMotion, Modifier.weight(1f).fillMaxWidth().then(markedModifier)) { leaf, placement, fold ->
        val modifier = placement.then(fold)
        when (leaf) {
            is TerminalLayoutNode.TopBar -> TerminalTopBar(
                entries = remember(interaction, leaf.items) {
                    interaction.toolbar(leaf.items.map { it.toolbarId }).also { composed ->
                        composed.ignored.forEach { Log.w(TAG, "terminal.toolbar@1 change ignored: $it") }
                    }.entries
                },
                onPluginItem = ::runBinding,
                compactLandscape = compactLandscape,
                tabStripShown = tabStripShown,
                title = title,
                leading = leading,
                tabs = tabs,
                current = current,
                waitingBadges = waitingBadges,
                copiedKey = clipboard.copied,
                onBack = onBack,
                onSelect = onSelect,
                onNew = onNew,
                onClose = ::requestClose,
                hardwareKeyboard = hardwareKeyboard,
                imeVisible = imeVisible,
                keyboardLabel = keyboardLabel,
                onToggleKeyboard = ::toggleKeyboard,
                onSessions = { showSessions = true },
                onAi = if (aiNext != null) {
                    { showAi = true }
                } else {
                    null
                },
                onPaste = { paste(current.key) },
                modifier = placement,
                fold = fold,
            ) {
                TerminalMoreMenu(
                    expanded = showMenu,
                    onExpandedChange = { showMenu = it },
                    runtime = runtime,
                    agentActive = agentActive,
                    keepScreenOn = keepScreenOn,
                    onKeepScreenOn = { keepScreenOn = it },
                    pluginActions = pluginActions,
                    pluginActionRunning = pluginActionRunning,
                    onPluginAction = onPluginAction,
                    onCloseSession = { requestClose(current.key) },
                )
            }
            is TerminalLayoutNode.PluginStatus -> PluginStatusRows(pluginStatuses, pluginStatusOpens, onPluginStatus, modifier)
            is TerminalLayoutNode.SessionTabs -> Reveal(visible = showTabStrip, modifier = modifier) {
                SessionTabStrip(tabs, current.key, waitingBadges, clipboard.copied, onSelect = onSelect, onNew = onNew, onClose = ::requestClose)
            }
            is TerminalLayoutNode.TerminalView -> terminalViews(modifier) { viewsModifier ->
                SessionViews(
                    currentKey = current.key,
                    workspace = workspace,
                    terminalColors = terminalColors,
                    sessionConnected = sessionConnected,
                    hardwareKeyboard = hardwareKeyboard,
                    bellVibrate = bellVibrate,
                    fontSize = fontSize,
                    onFontSize = onFontSize,
                    announce = !overlayOpen,
                    accessibilityControls = accessibilityControls,
                    // Suspend vterm resizes only while the keyboard is actively sliding up so
                    // per-frame IME animations never stall on reflow/SIGWINCH; a fold in the
                    // layout holds them the same way until it settles.
                    resizeSuspended = imeShowing || layoutMotion.settling,
                    gestureMode = gestureMode,
                    onToggleChrome = if (doubleTapHidesBar) ::toggleChrome else null,
                    chromeActionLabel = stringResource(if (chromeHidden) R.string.terminal_show_bar else R.string.terminal_hide_bar),
                    gestures = interaction.gestures,
                    onGestureAction = ::runBinding,
                    wordCharacters = interaction.wordCharacters,
                    decorations = interaction.decorations,
                    onKey = onKey,
                    keyboardHeld = keyboardHeld,
                    focusRequests = focusRequests,
                    onShowKeyboard = ::showKeyboard,
                    onPaste = ::paste,
                    onCopied = { key, text -> clipboard.copy("", text, item = key) },
                    modifier = viewsModifier.pointerInput(Unit) {
                        // A touch anywhere ends a tip early; it is only watched, never consumed.
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                            tip = null
                        }
                    },
                )
            }
            is TerminalLayoutNode.SessionState -> Reveal(visible = !sessionConnected, modifier = modifier) {
                if (current.ended) {
                    // The process is gone for good: say so where a connection bar would sit, with the
                    // one thing left to do with the session. Nothing runs in it, so closing needs no ask.
                    Surface(color = MaterialTheme.colorScheme.surface) {
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 16.dp, end = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                blockedOpen ?: stringResource(R.string.session_ended),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                            )
                            if (blockedOpen != null && onRetryOpen != null) {
                                ActionTextButton(onClick = onRetryOpen) { Text(stringResource(R.string.retry)) }
                            }
                            ActionTextButton(onClick = { onClose(current.key) }) {
                                Text(stringResource(R.string.close_session))
                            }
                        }
                    }
                } else {
                    statusBar()
                }
            }
            is TerminalLayoutNode.AgentBar -> Reveal(visible = aiEnabled && agentState != AgentState.Idle, modifier = modifier) {
                AgentBar(
                    state = agentState,
                    onStop = { agent?.stop() },
                    onAnswer = { agent?.answer(it) },
                    onDismiss = { agent?.dismiss() },
                    onReport = onReportAi,
                    onExpand = { showAi = true },
                )
            }
            is TerminalLayoutNode.ExtraKeys -> Reveal(visible = !hardwareKeyboard, modifier = modifier) {
                ExtraKeysBar(
                    rows = extraRows,
                    modifiers = runtime?.modifierManager,
                    background = extraKeysBg,
                    activeBackground = extraKeyActiveBg,
                    color = terminalFg,
                    rowHeight = extraKeyRowHeight,
                    allCaps = "extra-keys-text-all-caps" in termuxProperties.explicitKeys && termuxProperties.extraKeysTextAllCaps,
                    onKey = ::pressKey,
                    onPluginKey = { pluginKey ->
                        if (keyVibrate) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        onPluginKey(pluginKey)
                    },
                    pluginKeyRunning = pluginKeyRunning,
                    imeVisible = imeVisible,
                    keyboardLabel = keyboardLabel,
                    onToggleKeyboard = ::toggleKeyboard,
                )
            }
            // Pages are drawn in the app's colors, like the bars, not the terminal's.
            is TerminalLayoutNode.PluginPage -> Surface(modifier, color = MaterialTheme.colorScheme.surface) {
                pluginPage(leaf.pluginId, leaf.page, current.key, Modifier.fillMaxSize())
            }
            is TerminalLayoutNode.Spacer -> Box(modifier)
        }
    }
    }
    }
    TerminalTip(
        text = tipMessage.takeIf { tip != null },
        modifier = Modifier.align(Alignment.TopCenter).padding(top = 16.dp, start = 16.dp, end = 16.dp),
    )
    if (showMenu) {
        // Intercept outside taps without stealing focus so the menu closes cleanly while the IME stays up.
        Box(
            Modifier.fillMaxSize().pointerInput(Unit) {
                detectTapGestures { showMenu = false }
            },
        )
    }
    }

    confirmClose?.let { key ->
        tabs.find { it.key == key }?.let { tab ->
            CloseSessionDialog(
                number = tab.number,
                running = confirmCloseRunning ?: tab.running,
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
        AiChatSheet(
            chat = chat,
            agentState = agentState,
            defaultModel = aiModel,
            includes = listOfNotNull(
                aiSystem.takeIf { aiSendsContext },
                outputLabel,
            ),
            loadModels = aiLoadModels,
            onSend = { text ->
                hideKeyboard()
                workspace.start(current.key, text, next, aiApproval)
            },
            onStop = { agent?.stop() },
            onAnswer = { agent?.answer(it) },
            onSwitchModel = { workspace.switchModel(current.key, it) },
            canCompact = agent?.canCompact == true,
            onCompact = { workspace.requestCompaction(current.key) },
            onOpenMcp = {
                showAi = false
                onOpenMcp()
            },
            onDismiss = { showAi = false },
        )
    }

    if (showPlugins && sessionMarks.visible) {
        SessionPluginSheet(
            marks = sessionMarks,
            names = pluginNames,
            canShowOriginal = sessionMarks.outputRewritten && runtime?.realEmulator != null,
            onShowOriginal = {
                runtime?.showingOriginal = true
                showPlugins = false
            },
            onPause = onPauseInSession,
            onResume = onResumeInSession,
            onOpenCall = onOpenPluginCall,
            onDismiss = { showPlugins = false },
        )
    }

    if (showSessions) {
        val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        val now = rememberNow()
        ModalBottomSheet(
            onDismissRequest = { showSessions = false },
            sheetState = state,
            contentWindowInsets = appBottomSheetInsets,
        ) {
            Column(
                Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)
                    .animateContentSize(tween(SHORT_UI_TRANSITION_MS)),
            ) {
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
                        AppIcon(R.drawable.ic_add, modifier = Modifier.padding(end = 4.dp).size(INLINE_ICON_SIZE))
                        Text(stringResource(R.string.new_session))
                    }
                }
                tabs.forEach { tab ->
                    key(tab.key) {
                        val selected = tab.key == current.key
                    val waitingForAi = tab.key != current.key && tab.key in waitingBadges
                    SessionRow(
                        title = facts(stringResource(R.string.session_number, tab.number), relativeTime(tab.lastActiveAt, now)),
                        onClose = { requestClose(tab.key) },
                        modifier = Modifier.actionSelection(selected = selected, role = Role.Tab) {
                            showSessions = false
                            onSelect(tab.key)
                        },
                        leading = {
                            Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                                if (selected) AppIcon(R.drawable.ic_check)
                            }
                        },
                        directory = if (waitingForAi) null else tab.directory,
                        lastCommand = if (waitingForAi) null else tab.lastCommand,
                        supportingBefore = when {
                            waitingForAi -> {
                                {
                                    Text(
                                        stringResource(R.string.ai_waiting_confirmation),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.primary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            tab.ended -> {
                                {
                                    Text(
                                        stringResource(R.string.session_ended),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            else -> null
                        },
                    )
                    }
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

/** The keys that repeat while held, as termux-app's PRIMARY_REPETITIVE_KEYS, and the arrow symbols plugin layouts name them by. */
internal fun isRepeatableExtraKey(name: String): Boolean = name.trim() in REPEATABLE_EXTRA_KEYS

private val REPEATABLE_EXTRA_KEYS = setOf(
    "UP", "DOWN", "LEFT", "RIGHT", "BKSP", "DEL", "PGUP", "PGDN",
    "↑", "↓", "←", "→",
)

/** What a screen reader says for a key: its full name, since arrows and abbreviations read poorly on their own. */
@Composable
private fun spokenKeyName(name: String): String = when (name) {
    "↑", "UP" -> stringResource(R.string.key_up)
    "↓", "DOWN" -> stringResource(R.string.key_down)
    "←", "LEFT" -> stringResource(R.string.key_left)
    "→", "RIGHT" -> stringResource(R.string.key_right)
    "PGUP" -> stringResource(R.string.key_page_up)
    "PGDN" -> stringResource(R.string.key_page_down)
    "/" -> stringResource(R.string.key_slash)
    "-" -> stringResource(R.string.key_minus)
    else -> name
}

@Composable
private fun ExtraKey(
    label: String,
    active: Boolean,
    activeBackground: Color,
    onClick: () -> Unit,
    color: Color,
    modifier: Modifier,
    /** A plugin key's own icon, drawn in place of its label. */
    icon: Int? = null,
    /** What a screen reader says for a key whose label is not its name; null speaks [label]. */
    spokenLabel: String? = null,
    /** A script key whose run has not finished: progress replaces the face. */
    busy: Boolean = false,
    /** A modifier key: the screen reader says whether it is on. */
    modifierKey: Boolean = false,
    repeatable: Boolean = false,
    /** A long press on a modifier locks it; null leaves a long press to nothing. */
    onLongClick: (() -> Unit)? = null,
    /** The key a swipe up on this key shows and sends; null when the key has none. */
    popup: TermuxExtraKey? = null,
    onPopup: () -> Unit = {},
) {
    val spoken = spokenLabel ?: spokenKeyName(label)
    val pressModifier = if (repeatable) {
        Modifier.actionRepeatableRow(onClick = onClick)
    } else {
        Modifier.actionRow(onLongClick = onLongClick, onClick = onClick)
    }
    // The key's size puts the popup just above it; the popup shows while the finger is above the key.
    var keySize by remember { mutableStateOf(IntSize.Zero) }
    var raised by remember { mutableStateOf(false) }
    val popupModifier = if (popup == null) {
        Modifier
    } else {
        Modifier.pointerInput(popup) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                var change: PointerInputChange
                var above: Boolean
                do {
                    change = awaitPointerEvent(PointerEventPass.Initial).changes.first()
                    // Y is measured from the key's top edge, so a finger above it is swiping up.
                    above = change.position.y < 0f
                    raised = above
                } while (change.pressed)
                raised = false
                if (above) {
                    change.consume()
                    onPopup()
                }
            }
        }
    }
    Box(
        // Ctrl and Alt stay held for the next key, as in Termux, and show it.
        modifier.onSizeChanged { keySize = it }
            .background(if (active) activeBackground else Color.Transparent)
            .then(pressModifier)
            .then(popupModifier)
            .clearAndSetSemantics {
                role = Role.Button
                contentDescription = spoken
                if (modifierKey) selected = active
            },
        contentAlignment = Alignment.Center,
    ) {
        when {
            busy -> CircularProgressIndicator(Modifier.size(INLINE_PROGRESS_SIZE), strokeWidth = 2.dp, color = color)
            icon != null -> androidx.compose.material3.Icon(
                androidx.compose.ui.res.painterResource(icon),
                contentDescription = null,
                tint = color,
                modifier = Modifier.size(20.dp),
            )
            else -> Text(label, style = TerminalTextStyle.copy(fontSize = 12.sp), color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (popup != null) {
            val keyHeight = with(LocalDensity.current) { keySize.height.toDp() }
            AnimatedVisibility(
                visible = raised,
                modifier = Modifier.align(Alignment.TopCenter).offset(y = -keyHeight).zIndex(1f),
                enter = fadeIn(tween(SHORT_UI_TRANSITION_MS / 2)),
                exit = fadeOut(tween(SHORT_UI_TRANSITION_MS)),
            ) {
                Surface(shape = PressShape, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Text(
                        popup.display,
                        style = TerminalTextStyle.copy(fontSize = 12.sp),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
            }
        }
    }
}

/**
 * One cell of the keys row: a built-in or layout key by [extra] (drawn as its [label]), or a plugin's
 * script or page key, or a plugin's text key typed as its label.
 */
private data class ExtraCell(
    val label: String,
    val pluginKey: PluginExtraKey? = null,
    val icon: Int? = null,
    val pluginName: String = "",
    val extra: TermuxExtraKey? = null,
) {
    /** What a press sends. */
    val pressed: TermuxExtraKey get() = extra ?: TermuxExtraKey.plain(label)
}

/**
 * One row per plugin under the top bar, each saying whose line it is because the app writes the
 * source, not the plugin. A line with something to open is a button. The block grows and fades
 * with the first line and the last; the text itself changes in place, since a status may
 * change every few seconds and animating each change would flicker.
 */
@Composable
private fun PluginStatusRows(
    statuses: List<TerminalPluginStatus>,
    opens: (TerminalPluginStatus) -> Boolean,
    onOpen: (TerminalPluginStatus) -> Unit,
    modifier: Modifier = Modifier,
) {
    // Keep the last rows on screen while the block shrinks away.
    var shown by remember { mutableStateOf(statuses) }
    SideEffect { if (statuses.isNotEmpty()) shown = statuses }
    Reveal(visible = statuses.isNotEmpty(), modifier = modifier, label = "plugin status") {
        Surface(color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxWidth().animateContentSize(tween(SHORT_UI_TRANSITION_MS))) {
                // A plugin may push several lines, so the position tells them apart.
                shown.forEachIndexed { index, status ->
                    key(status.pluginId, index) {
                        val tappable = opens(status)
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .then(if (tappable) Modifier.actionRow(onClick = { onOpen(status) }) else Modifier)
                                .heightIn(min = 40.dp)
                                .padding(horizontal = 16.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                facts(status.status, keepTogether(status.pluginName.resolve())),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (tappable) {
                                AppIcon(R.drawable.ic_chevron)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Session tabs for wide screens: one tap to switch, a close button on each tab and a new-session button at the end. */
@Composable
private fun SessionTabStrip(
    tabs: List<TerminalTab>,
    currentKey: String,
    aiWaiting: Set<String>,
    copiedKey: String? = null,
    onSelect: (String) -> Unit,
    onNew: () -> Unit,
    onClose: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Surface(color = colors.surface, modifier = modifier) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 4.dp)
                .animateContentSize(tween(SHORT_UI_TRANSITION_MS)),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            tabs.forEach { tab ->
                key(tab.key) {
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
                                modifier = Modifier.padding(end = 6.dp).size(INLINE_ICON_SIZE),
                            )
                        }
                        AnimatedContent(
                            targetState = tab.key == currentKey && copiedKey == tab.key,
                            transitionSpec = { fadeIn(tween(SHORT_UI_TRANSITION_MS)) togetherWith fadeOut(tween(SHORT_UI_TRANSITION_MS)) },
                            label = "tab clipboard copied",
                        ) { copied ->
                            Text(
                                if (copied) stringResource(R.string.copied_to_clipboard)
                                else facts(
                                    stringResource(R.string.session_number, tab.number),
                                    tab.directory,
                                    stringResource(R.string.session_ended).takeIf { tab.ended },
                                ),
                                style = MaterialTheme.typography.labelLarge,
                                maxLines = 1,
                            )
                        }
                        ActionIconButton(onClick = { onClose(tab.key) }) {
                            AppIcon(R.drawable.ic_close, modifier = Modifier.size(TRAILING_ICON_SIZE), description = stringResource(R.string.close_session))
                        }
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

/**
 * The terminal area: the termlib surface draws the session's emulator; it owns gestures,
 * selection, scrollback and the IME, so no input handling is layered on top here. Switching
 * sessions crossfades the terminal area; the bars around it stay put.
 */
@Composable
private fun SessionViews(
    currentKey: String,
    workspace: TerminalWorkspace,
    terminalColors: PluginTerminalColors,
    sessionConnected: Boolean,
    hardwareKeyboard: Boolean,
    bellVibrate: Boolean,
    fontSize: Int,
    onFontSize: (Int) -> Unit,
    announce: Boolean,
    accessibilityControls: Boolean,
    resizeSuspended: Boolean,
    gestureMode: Boolean,
    onToggleChrome: (() -> Unit)?,
    chromeActionLabel: String,
    gestures: Map<String, TerminalBinding>,
    onGestureAction: (TerminalBinding) -> Unit,
    wordCharacters: String,
    decorations: List<PluginDecoration>,
    onKey: ((KeyEvent) -> Boolean)?,
    /** A plugin keeps the soft keyboard down until the person asks for it. */
    keyboardHeld: Boolean,
    /** Each session's surface registers its requester here; the keyboard toggle focuses the current one. */
    focusRequests: MutableMap<String, FocusRequester>,
    onShowKeyboard: (String) -> Unit,
    onPaste: (String) -> Unit,
    onCopied: (key: String, text: String) -> Unit,
    modifier: Modifier,
) {
    val view = LocalView.current
    val bell = remember { TerminalBell(view.context) }
    DisposableEffect(bell) { onDispose { bell.release() } }
    val terminalBg = terminalColor(terminalColors.background)
    androidx.compose.animation.Crossfade(
        targetState = currentKey,
        modifier = modifier,
        animationSpec = tween(SHORT_UI_TRANSITION_MS * 2),
        label = "session",
    ) { key ->
        val shownRuntime = workspace.runtime(key, terminalColors)
        if (shownRuntime == null) {
            Box(Modifier.fillMaxSize().background(terminalBg))
        } else {
            // While this session's AI works it, what the person types is paused; a dropped
            // connection keeps the screen but takes no input.
            val shownAgentActive = workspace.chatState(key)?.collectAsState()?.value?.status == AiChatStatus.RunningCommand
            val requester = remember(key) { FocusRequester() }
            DisposableEffect(key) {
                onDispose {
                    focusRequests.remove(key)
                    shownRuntime.onBell = null
                    shownRuntime.onClipboardCopy = null
                }
            }
            // A Termux environment's `bell-character` replaces the haptic tick; read here so a reload recomposes.
            val bellEffect = TermuxViewRules.bellEffect(shownRuntime.termuxView?.properties, bellVibrate)
            SideEffect {
                shownRuntime.userPaused = shownAgentActive
                shownRuntime.connected = sessionConnected
                shownRuntime.onBell = when (bellEffect) {
                    TermuxViewRules.BellEffect.None -> null
                    TermuxViewRules.BellEffect.Haptic -> {
                        { view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
                    }
                    else -> {
                        { bell.ring(bellEffect) }
                    }
                }
                shownRuntime.onClipboardCopy = { text ->
                    view.post {
                        onCopied(key, text)
                    }
                }
                focusRequests[key] = requester
            }
            TerminalSurface(
                runtime = shownRuntime,
                inputEnabled = sessionConnected && !shownAgentActive && !shownRuntime.showingOriginal,
                showSoftKeyboard = sessionConnected && !shownAgentActive && !shownRuntime.showingOriginal && !hardwareKeyboard && !keyboardHeld,
                focusRequester = requester,
                // A tap is the terminal's own request for input: the keyboard comes back
                // even after it was dismissed, as long as the session can take input. A
                // hardware keyboard keeps taps quiet — its soft-keyboard toggle is the
                // top-bar button, same as before.
                onTerminalTap = {
                    if (sessionConnected && !shownAgentActive && !hardwareKeyboard) onShowKeyboard(key)
                },
                onPasteRequest = { onPaste(key) },
                terminalColors = terminalColors,
                fontSize = fontSize,
                onFontSize = onFontSize,
                announce = announce,
                accessibilityControls = accessibilityControls,
                resizeSuspended = resizeSuspended,
                gestureMode = gestureMode,
                onToggleChrome = onToggleChrome,
                chromeActionLabel = chromeActionLabel,
                gestures = gestures,
                onGestureAction = onGestureAction,
                wordCharacters = wordCharacters,
                decorations = decorations,
                onKey = onKey,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

/** A plugin layout drawn as guarded work for its plugin (S-1); the default terminal is the app's own. */
@Composable
private fun GuardedLayout(pluginId: String?, tree: TerminalLayoutNode, content: @Composable () -> Unit) {
    if (pluginId == null) content() else CrashGuarded(pluginId, GuardKind.Layout, tree) { content() }
}

/** A plugin layout as the page's tree, or why the app could not make it one. */
private class PluginTreeResult(val tree: TerminalLayoutNode?, val failure: String?)

private const val TAG = "TerminalScreen"

/** The top bar: [entries] in their order, each drawn only when it can act in this window and session. */
@Composable
private fun TerminalTopBar(
    /** The items after the plugins' toolbar changes, in reading order. */
    entries: List<ToolbarEntry>,
    onPluginItem: (TerminalBinding) -> Unit,
    compactLandscape: Boolean,
    /** Whether the layout's session tabs are on screen under the bar. */
    tabStripShown: Boolean,
    title: String,
    leading: @Composable () -> Unit,
    tabs: List<TerminalTab>,
    current: TerminalTab,
    waitingBadges: Set<String>,
    copiedKey: String?,
    onBack: () -> Unit,
    onSelect: (String) -> Unit,
    onNew: () -> Unit,
    onClose: (String) -> Unit,
    hardwareKeyboard: Boolean,
    imeVisible: Boolean,
    keyboardLabel: String,
    onToggleKeyboard: () -> Unit,
    onSessions: () -> Unit,
    /** Opens the AI conversation; null while the assistant has no connection. */
    onAi: (() -> Unit)?,
    onPaste: () -> Unit,
    modifier: Modifier,
    /** Folds the bar's row; the bar's background stays behind the status bar while it folds. */
    fold: Modifier,
    more: @Composable () -> Unit,
) {
    // Compact phone landscape embeds SessionTabStrip right inside the single 44dp top bar so
    // tabs stay expanded without sacrificing a second row of vertical terminal space.
    val inlineTabs = compactLandscape && ToolbarEntry.App(TopBarItem.Title.toolbarId) in entries
    Surface(color = MaterialTheme.colorScheme.surface, modifier = modifier) {
        Row(
            fold.fillMaxWidth().statusBarsPadding().heightIn(min = if (compactLandscape) 44.dp else 64.dp).padding(end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            entries.forEach { entry ->
                val item = when (entry) {
                    is ToolbarEntry.App -> TopBarItem.ofToolbarId(entry.id)
                    is ToolbarEntry.Plugin -> {
                        val label = entry.label.resolve()
                        val binding = TerminalBinding(entry.pluginId, entry.action)
                        val icon = entry.icon
                        if (icon != null) {
                            ActionIconButton(onClick = { onPluginItem(binding) }) {
                                AppIcon(icon.drawableRes, description = label)
                            }
                        } else {
                            ActionTextButton(onClick = { onPluginItem(binding) }) { Text(label, maxLines = 1) }
                        }
                        null
                    }
                }
                when (item) {
                    null -> Unit
                    TopBarItem.Back -> ActionIconButton(onClick = onBack, modifier = Modifier.padding(start = 4.dp)) {
                        AppIcon(R.drawable.ic_back, description = stringResource(R.string.back))
                    }
                    TopBarItem.Title -> if (inlineTabs) {
                        SessionTabStrip(
                            tabs = tabs,
                            currentKey = current.key,
                            aiWaiting = waitingBadges,
                            copiedKey = copiedKey,
                            onSelect = onSelect,
                            onNew = onNew,
                            onClose = onClose,
                            modifier = Modifier.weight(1f),
                        )
                    } else {
                        Box(Modifier.padding(end = 12.dp)) { leading() }
                        Column(Modifier.weight(1f)) {
                            Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            AnimatedContent(
                                targetState = copiedKey == current.key,
                                transitionSpec = { fadeIn(tween(SHORT_UI_TRANSITION_MS)) togetherWith fadeOut(tween(SHORT_UI_TRANSITION_MS)) },
                                label = "terminal clipboard copied",
                            ) { copied ->
                                Text(
                                    if (copied) stringResource(R.string.copied_to_clipboard)
                                    else facts(stringResource(R.string.session_number, current.number), current.directory),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                    TopBarItem.KeyboardToggle -> if (hardwareKeyboard) {
                        ActionIconButton(onClick = onToggleKeyboard) {
                            AppIcon(if (imeVisible) R.drawable.ic_keyboard_hide else R.drawable.ic_keyboard, description = keyboardLabel)
                        }
                    }
                    TopBarItem.Sessions -> if (!tabStripShown && !inlineTabs) {
                        ActionIconButton(onClick = onSessions) {
                            // The count sits inside the tab outline, in the icon's own color, so it does not read as a notification.
                            Box(contentAlignment = Alignment.Center) {
                                AppIcon(R.drawable.ic_tab_outline, description = pluralStringResource(R.plurals.switch_session, tabs.size, tabs.size))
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
                    }
                    TopBarItem.Ai -> if (onAi != null) {
                        ActionIconButton(onClick = onAi) {
                            AppIcon(R.drawable.ic_ai, description = stringResource(R.string.ai_assistant))
                        }
                    }
                    TopBarItem.Paste -> ActionIconButton(onClick = onPaste) {
                        AppIcon(R.drawable.ic_paste, description = stringResource(R.string.paste))
                    }
                    TopBarItem.More -> more()
                }
            }
        }
    }
}

/** The top bar's "More" button and its menu. */
@Composable
private fun TerminalMoreMenu(
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    runtime: TerminalRuntime?,
    agentActive: Boolean,
    keepScreenOn: Boolean,
    onKeepScreenOn: (Boolean) -> Unit,
    pluginActions: List<TerminalPluginAction>,
    pluginActionRunning: (TerminalPluginAction) -> Boolean,
    onPluginAction: (TerminalPluginAction) -> Unit,
    onCloseSession: () -> Unit,
) {
    Box {
        ActionIconButton(onClick = { onExpandedChange(true) }) {
            AppIcon(R.drawable.ic_more_vert, description = stringResource(R.string.more_options))
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { onExpandedChange(false) },
            // Do not steal window focus so opening the menu never collapses the soft keyboard;
            // outside taps are handled by the transparent tap layer so edge back swipes don't
            // dismiss the menu before BackHandler sees it.
            properties = PopupProperties(focusable = false, dismissOnClickOutside = false),
        ) {
            if (!agentActive) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.reset_terminal)) },
                    onClick = {
                        onExpandedChange(false)
                        runtime?.reset()
                    },
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.keep_screen_on)) },
                trailingIcon = { Checkbox(checked = keepScreenOn, onCheckedChange = null) },
                onClick = { onKeepScreenOn(!keepScreenOn) },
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
                    onExpandedChange(false)
                    runtime?.composeController?.let {
                        it.toggleComposeMode()
                        it.syncImeShortcutInputMode(ImeShortcutInputMode.FORCE_ASCII)
                    }
                },
            )
            if (pluginActions.isNotEmpty()) {
                HorizontalDivider()
                pluginActions.forEach { pluginAction ->
                    val running = pluginActionRunning(pluginAction)
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(pluginAction.action.title.resolve())
                                PluginSourceLine(pluginAction.plugin.manifest.name)
                            }
                        },
                        enabled = !running,
                        trailingIcon = if (running) {
                            {
                                CircularProgressIndicator(
                                    Modifier.size(INLINE_PROGRESS_SIZE),
                                    strokeWidth = 2.dp,
                                )
                            }
                        } else {
                            null
                        },
                        onClick = {
                            onExpandedChange(false)
                            onPluginAction(pluginAction)
                        },
                    )
                }
                HorizontalDivider()
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.close_session), color = MaterialTheme.colorScheme.error) },
                onClick = {
                    onExpandedChange(false)
                    onCloseSession()
                },
            )
        }
    }
}

/** The extra keys rows and, at their end, the soft keyboard toggle. */
@Composable
private fun ExtraKeysBar(
    rows: List<List<ExtraCell>>,
    /** The session's modifiers, so held CTRL, ALT, SHIFT and FN show; null before the session has a screen. */
    modifiers: SessionModifierManager?,
    background: Color,
    activeBackground: Color,
    color: Color,
    /** The height of one row, scaled by terminal-toolbar-height. */
    rowHeight: Dp,
    /** Whether key labels are drawn in capitals, as extra-keys-text-all-caps asks. */
    allCaps: Boolean,
    onKey: (TermuxExtraKey) -> Unit,
    onPluginKey: (PluginExtraKey) -> Unit,
    pluginKeyRunning: (PluginExtraKey) -> Boolean,
    imeVisible: Boolean,
    keyboardLabel: String,
    onToggleKeyboard: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().background(background).height(rowHeight * rows.size),
    ) {
        Column(Modifier.weight(1f).fillMaxHeight()) {
            rows.forEach { row ->
                Row(Modifier.weight(1f).fillMaxWidth()) {
                    row.forEach { cell ->
                        val pluginKey = cell.pluginKey
                        val busy = pluginKey != null && pluginKeyRunning(pluginKey)
                        val name = cell.pressed.keys.singleOrNull()
                        val modifier = name?.takeIf { it in ExtraKeyModifiers }
                        val popup = if (pluginKey == null) cell.extra?.popup else null
                        ExtraKey(
                            label = if (allCaps) cell.label.uppercase() else cell.label,
                            active = modifier != null && modifiers?.active(modifier) == true,
                            activeBackground = activeBackground,
                            onClick = if (pluginKey == null) {
                                { onKey(cell.pressed) }
                            } else {
                                {
                                    // Scripts and pages are not session input, so a running AI command
                                    // or a dropped link does not block them.
                                    if (!busy) onPluginKey(pluginKey)
                                }
                            },
                            icon = cell.icon,
                            spokenLabel = if (pluginKey == null && cell.extra != null) {
                                spokenKeyName(cell.pressed.key)
                            } else {
                                cell.label.ifEmpty { cell.pluginName }
                            },
                            busy = busy,
                            modifierKey = modifier != null,
                            repeatable = pluginKey == null && name != null && isRepeatableExtraKey(name),
                            onLongClick = if (modifier != null && modifiers != null) {
                                { modifiers.lock(modifier) }
                            } else {
                                null
                            },
                            popup = popup,
                            onPopup = { if (popup != null) onKey(popup) },
                            color = color,
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                        )
                    }
                }
            }
        }
        Box(
            Modifier.width(56.dp).fillMaxHeight()
                .actionRow(onClickLabel = keyboardLabel, onClick = onToggleKeyboard)
                .semantics { contentDescription = keyboardLabel },
            contentAlignment = Alignment.Center,
        ) {
            androidx.compose.material3.Icon(
                androidx.compose.ui.res.painterResource(
                    if (imeVisible) R.drawable.ic_keyboard_hide else R.drawable.ic_keyboard,
                ),
                contentDescription = null,
                tint = color,
            )
        }
    }
}
