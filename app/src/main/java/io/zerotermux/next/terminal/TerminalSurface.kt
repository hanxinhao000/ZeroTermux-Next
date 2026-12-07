package io.zerotermux.next.terminal

import android.graphics.Typeface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import org.connectbot.terminal.ImeShortcutInputMode
import org.connectbot.terminal.Terminal
import org.connectbot.terminal.VTermKey

/**
 * The termlib terminal for one session: draws [TerminalRuntime.emulator] with the app's dark
 * colors, takes keyboard and IME input while [inputEnabled], and reports resizes back to the
 * transport through the runtime. Session chrome — bars, extra keys, dialogs — stays in
 * [TerminalScreen].
 */
@Composable
internal fun TerminalSurface(
    runtime: TerminalRuntime,
    inputEnabled: Boolean,
    showSoftKeyboard: Boolean,
    focusRequester: FocusRequester,
    onPasteRequest: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Terminal(
        terminalEmulator = runtime.emulator,
        modifier = modifier,
        typeface = Typeface.MONOSPACE,
        initialFontSize = TerminalTextStyle.fontSize,
        backgroundColor = TerminalBackground,
        foregroundColor = TerminalForeground,
        keyboardEnabled = inputEnabled,
        showSoftKeyboard = showSoftKeyboard,
        focusRequester = focusRequester,
        modifierManager = runtime.modifierManager,
        onPasteRequest = onPasteRequest,
        onComposeControllerAvailable = { runtime.composeController = it },
    )

    // While compose mode is on, a held CTRL or ALT must still reach the terminal as a shortcut:
    // ask the IME for ASCII/raw keys until the modifier is released (termlib's ImeShortcutInputMode).
    val ctrlHeld = runtime.modifierManager.ctrl
    val altHeld = runtime.modifierManager.alt
    LaunchedEffect(ctrlHeld, altHeld) {
        runtime.composeController?.syncImeShortcutInputMode(ImeShortcutInputMode.FORCE_ASCII)
    }
}

/**
 * One press on the extra keys row, as the bytes a terminal would send for it. Arrows, Home, End,
 * Esc and Tab go through the emulator so they get the right sequence for the current mode;
 * "/" and "-" are characters, CTRL/ALT only arm the one-shot modifiers, and the paging keys write
 * their escape to the session like the rest of the row's input.
 */
internal fun TerminalRuntime.pressExtraKey(label: String) {
    when (label) {
        "ESC" -> dispatch(VTermKey.ESCAPE)
        "TAB" -> dispatch(VTermKey.TAB)
        "↑" -> dispatch(VTermKey.UP)
        "↓" -> dispatch(VTermKey.DOWN)
        "←" -> dispatch(VTermKey.LEFT)
        "→" -> dispatch(VTermKey.RIGHT)
        "HOME" -> dispatch(VTermKey.HOME)
        "END" -> dispatch(VTermKey.END)
        "/" -> dispatchCharacter('/')
        "-" -> dispatchCharacter('-')
        "PGUP" -> sendPaging("\u001b[5~".toByteArray())
        "PGDN" -> sendPaging("\u001b[6~".toByteArray())
        "CTRL" -> modifierManager.toggleCtrl()
        "ALT" -> modifierManager.toggleAlt()
    }
}

private fun TerminalRuntime.dispatch(key: Int) {
    emulator.dispatchKey(modifierManager.mask, key)
    modifierManager.clearTransients()
}

private fun TerminalRuntime.dispatchCharacter(char: Char) {
    emulator.dispatchCharacter(modifierManager.mask, char.code)
    modifierManager.clearTransients()
}
