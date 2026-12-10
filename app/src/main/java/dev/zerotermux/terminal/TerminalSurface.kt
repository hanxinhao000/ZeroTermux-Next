package dev.zerotermux.terminal

import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.background
import android.graphics.Typeface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import dev.zerotermux.plugins.PluginTerminalColors
import org.connectbot.terminal.ImeShortcutInputMode
import org.connectbot.terminal.Terminal
import org.connectbot.terminal.VTermKey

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
    showSoftKeyboard: Boolean,
    focusRequester: FocusRequester,
    onPasteRequest: () -> Unit,
    terminalColors: PluginTerminalColors? = null,
    modifier: Modifier = Modifier,
) {
    val background = terminalColor(terminalColors?.background ?: 0xFF15161B.toInt())
    // termlib draws the first cell flush with its bounds, so the cursor touched the top bar and
    // text the screen edge; a margin in the terminal's own color keeps it off both.
    Box(modifier.background(background).padding(TERMINAL_MARGIN)) {
        Terminal(
            terminalEmulator = runtime.emulator,
            modifier = Modifier.fillMaxSize(),
            typeface = Typeface.MONOSPACE,
            initialFontSize = TerminalTextStyle.fontSize,
            backgroundColor = background,
            foregroundColor = terminalColor(terminalColors?.foreground ?: 0xFFE4E4EA.toInt()),
            keyboardEnabled = inputEnabled,
            showSoftKeyboard = showSoftKeyboard,
            focusRequester = focusRequester,
            modifierManager = runtime.modifierManager,
            onPasteRequest = onPasteRequest,
            onComposeControllerAvailable = { runtime.composeController = it },
        )
    }

    // The palette lives on the emulator, so a scheme change recolors every open session at once.
    LaunchedEffect(terminalColors) { runtime.applyColors(terminalColors) }

    // While compose mode is on, a held CTRL or ALT must still reach the terminal as a shortcut:
    // ask the IME for ASCII/raw keys until the modifier is released (termlib's ImeShortcutInputMode).
    val ctrlHeld = runtime.modifierManager.ctrl
    val altHeld = runtime.modifierManager.alt
    LaunchedEffect(ctrlHeld, altHeld) {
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
        label.length == 1 -> dispatchCharacter(label[0], mask)
        // Anything longer is a literal text snippet the plugin wants typed.
        else -> emulator.pasteText(label)
    }
}

/** Key names a plugin layout may use, mapped to the emulator's key codes. */
private val ExtraKeyNames = mapOf(
    "ESC" to VTermKey.ESCAPE,
    "TAB" to VTermKey.TAB,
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
