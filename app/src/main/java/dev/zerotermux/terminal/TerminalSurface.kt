package dev.zerotermux.terminal

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Alignment
import dev.zerotermux.common.InlineTag
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import kotlinx.coroutines.delay
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlin.math.roundToInt
import dev.zerotermux.plugins.TERMINAL_FONT_SIZES
import dev.zerotermux.plugins.layout.TerminalBinding
import dev.zerotermux.R
import dev.zerotermux.plugins.layout.PluginDecoration
import androidx.core.content.res.ResourcesCompat
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.ui.input.key.KeyEvent
import org.connectbot.terminal.TerminalGesture
import org.connectbot.terminal.TerminalMouseMode
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import dev.zerotermux.plugins.PluginTerminalColors
import org.connectbot.terminal.ImeShortcutInputMode
import org.connectbot.terminal.Terminal
import org.connectbot.terminal.TerminalScrollbar
import org.connectbot.terminal.VTermKey
import org.connectbot.terminal.TerminalAccessibilityOptions

/**
 * The termlib terminal for one session: draws [TerminalRuntime.emulator] with the app's dark
 * colors or the selected plugin scheme and the session's [TerminalRuntime.rendering], takes
 * keyboard and IME input while [inputEnabled], and reports resizes back to the transport through
 * the runtime. Session chrome — bars, extra keys, dialogs — stays in [TerminalScreen].
 */
@Composable
internal fun TerminalSurface(
    runtime: TerminalRuntime,
    inputEnabled: Boolean,
    /** Whether termlib's ImeInputView should allow and request the soft keyboard on entry. */
    showSoftKeyboard: Boolean = false,
    focusRequester: FocusRequester,
    onTerminalTap: () -> Unit,
    onPasteRequest: () -> Unit,
    terminalColors: PluginTerminalColors = BuiltInSchemes.Dark,
    /** The font size in sp; a pinch previews a new size and [onFontSize] receives it on release. */
    fontSize: Int,
    onFontSize: (Int) -> Unit,
    /**
     * False while something else on the page owns attention (a menu, sheet or dialog): the
     * screen reader stops reading new output, and what arrives meanwhile is not read later.
     */
    announce: Boolean = true,
    /** Shows termlib's review and input controls under the terminal, from the terminal settings. */
    accessibilityControls: Boolean = false,
    /** Holds terminal dimensions steady while a menu, sheet or dialog covers the terminal. */
    resizeSuspended: Boolean = false,
    /** Enables optional gesture mode (swipe up/down for arrows, double-tap for Tab). */
    gestureMode: Boolean = false,
    /**
     * Hides or shows the page's top bar: a double tap, or a two-finger double tap (also in gesture
     * mode, where a double tap is Tab). Programs that take the mouse keep every tap.
     */
    onToggleChrome: (() -> Unit)? = null,
    /** Label of the screen reader action that does the same, since a double tap is the reader's own gesture. */
    chromeActionLabel: String = "",
    /**
     * Gestures plugins rebound (terminal.gesture@1), by contract name; empty leaves every
     * gesture as it is. A bound gesture runs [onGestureAction] instead of its default, and one
     * bound to nothing just loses its default. Programs that take the mouse keep every tap.
     */
    gestures: Map<String, TerminalBinding> = emptyMap(),
    onGestureAction: (TerminalBinding) -> Unit = {},
    /** Characters a word selection also takes as part of a word. */
    wordCharacters: String = "",
    /** Plugins' terminal.decorations@1 rules, outermost plugin first, drawn over the session's own rendering. */
    decorations: List<PluginDecoration> = emptyList(),
    /** Asked first for every key event (terminal.keyboard@1); true means it was handled. */
    onKey: ((KeyEvent) -> Boolean)? = null,
    modifier: Modifier = Modifier,
) {
    val background = terminalColor(terminalColors.background)
    val foreground = terminalColor(terminalColors.foreground)
    val rendering = runtime.rendering
    val drawnDecorations = remember(rendering.decorations, decorations) { rendering.decorations.withPlugin(decorations) }
    val context = LocalContext.current
    // The app's own monospace font: some phone makers replace the system monospace font with one
    // whose glyphs are not equally wide, which spaced letters unevenly and broke the borders
    // of text interfaces drawn with box characters.
    val bundledTypeface = remember(context) { checkNotNull(ResourcesCompat.getFont(context, R.font.jetbrains_mono_nerd_font_mono_regular)) }
    val termux = runtime.termuxView
    // A Termux environment's own ~/.termux/font.ttf replaces it; an unreadable file keeps the app's font.
    val fontFile = termux?.style?.fontFile
    val fontStamp = termux?.style?.fontStamp
    val typeface = remember(bundledTypeface, fontFile, fontStamp) {
        fontFile?.let(::loadTermuxFont) ?: bundledTypeface
    }
    val properties = termux?.properties
    val (marginHorizontal, marginVertical) = TermuxViewRules.margins(properties, rendering.padding)
    val linkTapOpens = TermuxViewRules.linkTapOpens(properties)
    var pinchScale by remember { mutableFloatStateOf(1f) }
    var pinchOrigin by remember { mutableStateOf(TransformOrigin.Center) }
    var pendingFontSize by remember { mutableStateOf<Int?>(null) }
    var gestureHint by remember { mutableStateOf<String?>(null) }
    var gestureHintSeq by remember { mutableStateOf(0) }
    val currentFontSize by rememberUpdatedState(fontSize)
    val currentOnFontSize by rememberUpdatedState(onFontSize)
    val currentOnToggleChrome by rememberUpdatedState(onToggleChrome)
    val currentGestures by rememberUpdatedState(gestures)
    val currentOnGestureAction by rememberUpdatedState(onGestureAction)
    var lastTwoFingerTapEnd by remember { mutableLongStateOf(0L) }

    LaunchedEffect(gestureHintSeq) {
        if (gestureHint != null) {
            delay(550)
            gestureHint = null
        }
    }

    // Keep the preview scale until the committed font size actually recomposes, avoiding a
    // one-frame snap back to the old size before the resized cells draw.
    LaunchedEffect(fontSize, pendingFontSize) {
        if (pendingFontSize != null && fontSize == pendingFontSize) {
            pinchScale = 1f
            pinchOrigin = TransformOrigin.Center
            pendingFontSize = null
        }
    }

    // termlib's own pinch only magnifies until release; the minimum and maximum equal to the
    // size turn it off, and the gesture here changes the size itself. The new size is applied
    // once on release, so the terminal reflows once instead of on every frame of the pinch.
    // The rendering's padding is drawn in the terminal's own color.
    Box(
        modifier.background(background).clipToBounds().pointerInput(Unit) {
            awaitEachGesture {
                val first = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                var pinching = false
                var gestureScale = 1f
                // A two-finger tap: two fingers down together, neither moving, both up quickly.
                // Two of them in a row hide or show the bar; the pinch below takes over any
                // gesture that moves.
                val origins = mutableMapOf(first.id to first.position)
                var mostFingers = 1
                var secondFingerAt = 0L
                var travelled = false
                var lastEvent = first.uptimeMillis
                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val pressedCount = event.changes.count { it.pressed }
                    lastEvent = event.changes.first().uptimeMillis
                    event.changes.forEach { change ->
                        val origin = origins.getOrPut(change.id) { change.position }
                        if ((change.position - origin).getDistance() > viewConfiguration.touchSlop) travelled = true
                    }
                    if (pressedCount > mostFingers) {
                        mostFingers = pressedCount
                        if (pressedCount == 2) secondFingerAt = lastEvent
                    }
                    // A pinch a plugin rebound changes no size; it runs once the fingers lift.
                    if (pressedCount >= 2 && PINCH in currentGestures) {
                        pinching = true
                    } else if (pressedCount >= 2) {
                        if (!pinching) {
                            pinching = true
                            gestureScale = 1f
                            pendingFontSize = null
                        }
                        val centroid = event.calculateCentroid(useCurrent = true)
                        if (size.width > 0 && size.height > 0 && centroid.isSpecified) {
                            pinchOrigin = TransformOrigin(
                                (centroid.x / size.width).coerceIn(0f, 1f),
                                (centroid.y / size.height).coerceIn(0f, 1f),
                            )
                        }
                        val base = currentFontSize
                        val min = TERMINAL_FONT_SIZES.first.toFloat() / base
                        val max = TERMINAL_FONT_SIZES.last.toFloat() / base
                        gestureScale = (gestureScale * event.calculateZoom()).coerceIn(min, max)
                        pinchScale = gestureScale
                    }
                    if (pinching) event.changes.forEach { it.consume() }
                } while (event.changes.any { it.pressed })
                val twoFingerTap = mostFingers == 2 && !travelled &&
                    secondFingerAt - first.uptimeMillis <= TWO_FINGER_LANDING_MS &&
                    lastEvent - first.uptimeMillis <= viewConfiguration.longPressTimeoutMillis
                if (!twoFingerTap) {
                    lastTwoFingerTapEnd = 0L
                } else if (currentOnToggleChrome == null || runtime.emulator.mouseMode != TerminalMouseMode.NONE) {
                    lastTwoFingerTapEnd = 0L
                } else if (first.uptimeMillis - lastTwoFingerTapEnd <= viewConfiguration.doubleTapTimeoutMillis) {
                    lastTwoFingerTapEnd = 0L
                    currentOnToggleChrome?.invoke()
                } else {
                    lastTwoFingerTapEnd = lastEvent
                }
                val pinchBinding = currentGestures[PINCH]
                if (pinching && pinchBinding != null) {
                    if (travelled) currentOnGestureAction(pinchBinding)
                } else if (pinching) {
                    val base = currentFontSize
                    val target = (base * gestureScale).roundToInt().coerceIn(TERMINAL_FONT_SIZES)
                    if (target != base) {
                        pendingFontSize = target
                        currentOnFontSize(target)
                    } else {
                        pinchScale = 1f
                        pinchOrigin = TransformOrigin.Center
                    }
                }
            }
        }.padding(horizontal = marginHorizontal, vertical = marginVertical),
    ) {
        val shown = runtime.shownEmulator
        key(runtime, shown) {
            Terminal(
                terminalEmulator = shown,
                modifier = Modifier.fillMaxSize().graphicsLayer {
                    scaleX = pinchScale
                    scaleY = pinchScale
                    transformOrigin = pinchOrigin
                },
                typeface = typeface,
                initialFontSize = fontSize.sp,
                minFontSize = fontSize.sp,
                maxFontSize = fontSize.sp,
                backgroundColor = background,
                foregroundColor = foreground,
                selectionBackgroundColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.28f),
                selectionForegroundColor = foreground,
                keyboardEnabled = inputEnabled,
                // Let termlib's ImeInputView own initial show once attached, sized and window-focused;
                // passing false sets imeAllowed=false and fires hideIme() right after entry, aborting
                // our showSoftInput request.
                showSoftKeyboard = showSoftKeyboard,
                onTerminalTap = onTerminalTap,
                onHyperlinkClick = { url -> if (linkTapOpens) openTerminalUrl(context, url) },
                resizeSuspended = resizeSuspended,
                gestureMode = gestureMode,
                onToggleChrome = onToggleChrome,
                toggleChromeLabel = chromeActionLabel,
                onGesture = if (gestures.isEmpty()) {
                    null
                } else {
                    { gesture ->
                        val binding = currentGestures[gesture.contractName]
                        binding?.let(currentOnGestureAction)
                        binding != null
                    }
                },
                wordCharacters = wordCharacters,
                onInterceptKey = onKey,
                onGestureKey = { label ->
                    gestureHint = label
                    gestureHintSeq++
                },
                focusRequester = focusRequester,
                modifierManager = runtime.modifierManager,
                accessibilityState = runtime.accessibility,
                // The terminal takes the reader's focus once when it appears, unless another
                // layer is up; termlib only acts on these while a screen reader is on.
                accessibilityOptions = TerminalAccessibilityOptions(
                    announceOutput = announce,
                    announceCursor = announce,
                    requestInitialFocus = announce,
                    showControls = accessibilityControls,
                ),
                onPasteRequest = onPasteRequest,
                onComposeControllerAvailable = { runtime.composeController = it },
                decorations = drawnDecorations,
                // A rule with an action runs it (the same fixed actions a gesture takes); a link
                // without one opens its matched text like a link the program printed, http and https only.
                onDecorationClick = { click ->
                    val rule = decorations.firstOrNull { "${it.pluginId}/${it.rule.id}" == click.ruleId }
                    val action = rule?.rule?.action
                    if (rule != null && action != null) {
                        currentOnGestureAction(TerminalBinding(rule.pluginId, action))
                    } else {
                        openTerminalUrl(context, click.text)
                    }
                },
                cursorShape = rendering.cursorShape,
                cursorColor = termux?.style?.cursorColor?.let(::terminalColor) ?: Color.Unspecified,
                cursorBlinkRateMillis = TermuxViewRules.blinkIntervalMs(properties, CURSOR_BLINK_DEFAULT_MS),
                scrollbar = if (rendering.scrollbar) {
                    TerminalScrollbar(foreground.copy(alpha = SCROLLBAR_ALPHA), SHORT_UI_TRANSITION_MS)
                } else {
                    null
                },
            )
        }
        AnimatedVisibility(
            visible = gestureHint != null,
            enter = fadeIn(tween(SHORT_UI_TRANSITION_MS / 2)),
            exit = fadeOut(tween(SHORT_UI_TRANSITION_MS)),
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp),
        ) {
            InlineTag(text = gestureHint.orEmpty())
        }
    }

    // The palette lives on the emulator, so a scheme change recolors every open session at once.
    LaunchedEffect(runtime, terminalColors) { runtime.applyColors(terminalColors) }

    // While compose mode is on, a held CTRL or ALT must still reach the terminal as a shortcut:
    // ask the IME for ASCII/raw keys until the modifier is released (termlib's ImeShortcutInputMode).
    val ctrlHeld = runtime.modifierManager.ctrl
    val altHeld = runtime.modifierManager.alt
    LaunchedEffect(runtime, ctrlHeld, altHeld) {
        runtime.composeController?.syncImeShortcutInputMode(ImeShortcutInputMode.FORCE_ASCII)
    }
}

/** terminal.gesture@1's name for a two-finger pinch. */
private const val PINCH = "pinch"

/** terminal.gesture@1's name for the gesture. */
private val TerminalGesture.contractName: String
    get() = when (this) {
        TerminalGesture.Tap -> "tap"
        TerminalGesture.DoubleTap -> "double-tap"
        TerminalGesture.LongPress -> "long-press"
        TerminalGesture.SwipeLeft -> "swipe-left"
        TerminalGesture.SwipeRight -> "swipe-right"
        TerminalGesture.SwipeUp -> "swipe-up"
        TerminalGesture.SwipeDown -> "swipe-down"
    }

/** The scroll position bar in the terminal's text color, faint enough to read text under it. */
private const val SCROLLBAR_ALPHA = 0.45f

/** How far apart in time the two fingers of a tap may land; people never land them at the same instant. */
private const val TWO_FINGER_LANDING_MS = 120L

/** termlib's own length of one cursor blink phase. */
private const val CURSOR_BLINK_DEFAULT_MS = 500L

/**
 * The environment's font file as a typeface, or null when it is not a font: `createFromFile` would
 * hand back the proportional system font for a broken file, which cannot hold the cell grid.
 */
private fun loadTermuxFont(file: java.io.File): android.graphics.Typeface? =
    android.graphics.Typeface.Builder(file).build()

/** Opens http/https links tapped in the terminal; other schemes are ignored to keep untrusted output safe. */
private fun openTerminalUrl(context: Context, url: String) {
    val uri = Uri.parse(url)
    val scheme = uri.scheme?.lowercase()
    if (scheme != "http" && scheme != "https") return
    val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
    }
}

/** ARGB int to a Compose color; plugin schemes carry the same packing. */
internal fun terminalColor(argb: Int): Color = Color(argb.toLong() and 0xFFFF_FFFFL)

/** Extra keys that run the app's own action instead of sending input, as termux-app's TermuxTerminalExtraKeys does. */
internal val AppExtraKeys = setOf("KEYBOARD", "DRAWER", "PASTE", "SCROLL")

/** The modifier names an extra key or macro holds for the key after it. */
internal val ExtraKeyModifiers = setOf(SessionModifierManager.CTRL, SessionModifierManager.ALT, SessionModifierManager.SHIFT, SessionModifierManager.FN)

/**
 * The keys of one extra key or macro, as the bytes a terminal would send for them. A modifier in a
 * macro holds for the key after it; a lone modifier arms or locks the one-shot state instead. Labels
 * may also be plugin key names: "CTRL+x"/"ALT+x" combinations, single characters and text snippets.
 */
internal fun TerminalRuntime.pressExtraKeys(names: List<String>) {
    if (names.size == 1 && names[0] in ExtraKeyModifiers) {
        modifierManager.toggle(names[0])
        return
    }
    var held = 0
    for (name in names) {
        if (name in ExtraKeyModifiers) {
            held = held or modifierBit(name)
            continue
        }
        sendExtraKey(name, modifierManager.mask or held)
        held = 0
        modifierManager.clearTransients()
    }
}

/** The libvterm bit a modifier adds; FN has none, since a terminal has no function-modifier state. */
private fun modifierBit(name: String): Int = when (name) {
    SessionModifierManager.CTRL -> SessionModifierManager.MODIFIER_CTRL
    SessionModifierManager.ALT -> SessionModifierManager.MODIFIER_ALT
    SessionModifierManager.SHIFT -> SessionModifierManager.MODIFIER_SHIFT
    else -> 0
}

private fun TerminalRuntime.sendExtraKey(name: String, mask: Int) {
    when {
        name.startsWith("CTRL+") -> sendExtraKey(name.substringAfter('+'), mask or SessionModifierManager.MODIFIER_CTRL)
        name.startsWith("ALT+") -> sendExtraKey(name.substringAfter('+'), mask or SessionModifierManager.MODIFIER_ALT)
        // Key names first: the arrow keys are single characters ("↑"), and checking for one
        // character first sent them as text instead of as keys.
        ExtraKeyNames[name] != null -> dispatch(ExtraKeyNames.getValue(name), mask)
        name == "PGUP" -> sendPaging("\u001b[5~".toByteArray())
        name == "PGDN" -> sendPaging("\u001b[6~".toByteArray())
        name == "SPACE" -> dispatchCharacter(' ', mask)
        name.length == 1 -> dispatchCharacter(name[0], mask)
        // Anything longer is a literal text snippet the file or plugin wants typed.
        else -> emulator.pasteText(name)
    }
}

/** Key names a plugin layout may use, mapped to the emulator's key codes. */
private val ExtraKeyNames = mapOf(
    "ESC" to VTermKey.ESCAPE,
    "TAB" to VTermKey.TAB,
    "ENTER" to VTermKey.ENTER,
    "BKSP" to VTermKey.BACKSPACE,
    "DEL" to VTermKey.DEL,
    "INS" to VTermKey.INS,
    "F1" to VTermKey.FUNCTION_1,
    "F2" to VTermKey.FUNCTION_2,
    "F3" to VTermKey.FUNCTION_3,
    "F4" to VTermKey.FUNCTION_4,
    "F5" to VTermKey.FUNCTION_5,
    "F6" to VTermKey.FUNCTION_6,
    "F7" to VTermKey.FUNCTION_7,
    "F8" to VTermKey.FUNCTION_8,
    "F9" to VTermKey.FUNCTION_9,
    "F10" to VTermKey.FUNCTION_10,
    "F11" to VTermKey.FUNCTION_11,
    "F12" to VTermKey.FUNCTION_12,
    "↑" to VTermKey.UP, "UP" to VTermKey.UP,
    "↓" to VTermKey.DOWN, "DOWN" to VTermKey.DOWN,
    "←" to VTermKey.LEFT, "LEFT" to VTermKey.LEFT,
    "→" to VTermKey.RIGHT, "RIGHT" to VTermKey.RIGHT,
    "HOME" to VTermKey.HOME,
    "END" to VTermKey.END,
)

private fun TerminalRuntime.dispatch(key: Int, mask: Int = modifierManager.mask) {
    emulator.dispatchKey(mask, key)
    modifierManager.clearTransients()
}

private fun TerminalRuntime.dispatchCharacter(char: Char, mask: Int = modifierManager.mask) {
    emulator.dispatchCharacter(mask, char.code)
    modifierManager.clearTransients()
}
