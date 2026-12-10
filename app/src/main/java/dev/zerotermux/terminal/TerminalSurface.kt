package dev.zerotermux.terminal

import kotlin.math.roundToInt
import dev.zerotermux.plugins.TERMINAL_FONT_SIZES
import dev.zerotermux.R
import androidx.core.content.res.ResourcesCompat
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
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
import org.connectbot.terminal.VTermKey
import org.connectbot.terminal.TerminalAccessibilityOptions

/**
 * The termlib terminal for one session: draws [TerminalRuntime.emulator] with the app's dark
 * colors or the selected plugin scheme, takes keyboard and IME input while [inputEnabled], and
 * reports resizes back to the transport through the runtime. Session chrome — bars, extra keys,
 * dialogs — stays in [TerminalScreen].
 */
@Composable
internal fun TerminalSurface(
    runtime: TerminalRuntime,
    inputEnabled: Boolean,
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
    modifier: Modifier = Modifier,
) {
    val background = terminalColor(terminalColors.background)
    val context = LocalContext.current
    // The app's own monospace font: some phone makers replace the system monospace font with one
    // whose glyphs are not equally wide, which spaced letters unevenly and broke the borders
    // of text interfaces drawn with box characters.
    val typeface = remember(context) { checkNotNull(ResourcesCompat.getFont(context, R.font.jetbrains_mono_nl_regular)) }
    var pinchScale by remember { mutableFloatStateOf(1f) }
    // termlib's own pinch only magnifies until release; the minimum and maximum equal to the
    // size turn it off, and the gesture here changes the size itself. The new size is applied
    // once on release, so the terminal reflows once instead of on every frame of the pinch.
    // termlib draws the first cell flush with its bounds, so the cursor touched the top bar and
    // text the screen edge; a margin in the terminal's own color keeps it off both.
    Box(
        modifier.background(background).clipToBounds().pointerInput(fontSize) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                var pinching = false
                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.changes.count { it.pressed } >= 2) {
                        pinching = true
                        val min = TERMINAL_FONT_SIZES.first.toFloat() / fontSize
                        val max = TERMINAL_FONT_SIZES.last.toFloat() / fontSize
                        pinchScale = (pinchScale * event.calculateZoom()).coerceIn(min, max)
                    }
                    if (pinching) event.changes.forEach { it.consume() }
                } while (event.changes.any { it.pressed })
                if (pinching) {
                    onFontSize((fontSize * pinchScale).roundToInt().coerceIn(TERMINAL_FONT_SIZES))
                    pinchScale = 1f
                }
            }
        }.padding(TERMINAL_MARGIN),
    ) {
        key(runtime) {
            Terminal(
                terminalEmulator = runtime.emulator,
                modifier = Modifier.fillMaxSize().graphicsLayer {
                    scaleX = pinchScale
                    scaleY = pinchScale
                    transformOrigin = TransformOrigin(0f, 0f)
                },
                typeface = typeface,
                initialFontSize = fontSize.sp,
                minFontSize = fontSize.sp,
                maxFontSize = fontSize.sp,
                backgroundColor = background,
                foregroundColor = terminalColor(terminalColors.foreground),
                keyboardEnabled = inputEnabled,
                // The screen opens the IME itself for the terminal's input view: termlib's own
                // show goes through window insets and can run before the input view is the
                // served target, leaving the keyboard up with nothing to type into.
                showSoftKeyboard = false,
                onTerminalTap = onTerminalTap,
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
            )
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

/** Space between the terminal's cells and the bars and screen edges around it. */
private val TERMINAL_MARGIN = 4.dp

/** ARGB int to a Compose color; plugin schemes carry the same packing. */
internal fun terminalColor(argb: Int): Color = Color(argb.toLong() and 0xFFFF_FFFFL)

/**
 * One press on the extra keys row, as the bytes a terminal would send for it. Labels come in the
 * plugin key format (doc/plugins.md): built-in key names, "CTRL+x"/"ALT+x" combinations, single
 * characters and literal text snippets. Bare CTRL/ALT only arm the one-shot modifiers.
 */
internal fun TerminalRuntime.pressExtraKey(label: String) {
    when (val key = label.trim()) {
        "CTRL" -> modifierManager.toggleCtrl()
        "ALT" -> modifierManager.toggleAlt()
        else -> pressPluginKey(key)
    }
}

private fun TerminalRuntime.pressPluginKey(label: String) {
    when {
        label.startsWith("CTRL+") -> pressModified(label.substringAfter('+'), ctrl = true)
        label.startsWith("ALT+") -> pressModified(label.substringAfter('+'), alt = true)
        else -> pressNamedKey(label, modifierManager.mask)
    }
}

private fun TerminalRuntime.pressModified(label: String, ctrl: Boolean = false, alt: Boolean = false) {
    val mask = modifierManager.mask or
        (if (ctrl) SessionModifierManager.MODIFIER_CTRL else 0) or
        (if (alt) SessionModifierManager.MODIFIER_ALT else 0)
    // Key names first: the arrow keys are single characters ("↑"), and checking for one
    // character first sent them as text instead of as keys.
    when {
        ExtraKeyNames[label] != null -> dispatch(ExtraKeyNames.getValue(label), mask)
        label.length == 1 -> dispatchCharacter(label[0], mask)
        // A modifier cannot combine with a text snippet; send the text as typed.
        else -> emulator.pasteText(label)
    }
}

private fun TerminalRuntime.pressNamedKey(label: String, mask: Int) {
    when {
        ExtraKeyNames[label] != null -> dispatch(ExtraKeyNames.getValue(label), mask)
        label == "PGUP" -> sendPaging("\u001b[5~".toByteArray())
        label == "PGDN" -> sendPaging("\u001b[6~".toByteArray())
        label == "SPACE" -> dispatchCharacter(' ', mask)
        label.length == 1 -> dispatchCharacter(label[0], mask)
        // Anything longer is a literal text snippet the plugin wants typed.
        else -> emulator.pasteText(label)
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
