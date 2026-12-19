package dev.zerotermux.terminal

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key

/**
 * The terminal.keyboard@1 name of a key press, in the spelling `canonicalKey` gives the
 * plugins' bindings (modifiers in ctrl, alt, shift, meta order), or null for a key the
 * contract has no name for.
 */
internal fun KeyEvent.bindingName(): String? {
    val name = KEY_NAMES[key] ?: return null
    return keyBindingName(name, isCtrlPressed, isAltPressed, isShiftPressed, isMetaPressed)
}

/** Joins the held modifiers and the key the way bindings are spelled. */
internal fun keyBindingName(name: String, ctrl: Boolean, alt: Boolean, shift: Boolean, meta: Boolean): String =
    buildList {
        if (ctrl) add("ctrl")
        if (alt) add("alt")
        if (shift) add("shift")
        if (meta) add("meta")
        add(name)
    }.joinToString("+")

private val KEY_NAMES: Map<Key, String> = buildMap {
    listOf(
        Key.A, Key.B, Key.C, Key.D, Key.E, Key.F, Key.G, Key.H, Key.I, Key.J, Key.K, Key.L, Key.M,
        Key.N, Key.O, Key.P, Key.Q, Key.R, Key.S, Key.T, Key.U, Key.V, Key.W, Key.X, Key.Y, Key.Z,
    ).forEachIndexed { index, key -> put(key, ('a' + index).toString()) }
    listOf(Key.Zero, Key.One, Key.Two, Key.Three, Key.Four, Key.Five, Key.Six, Key.Seven, Key.Eight, Key.Nine)
        .forEachIndexed { index, key -> put(key, index.toString()) }
    listOf(Key.F1, Key.F2, Key.F3, Key.F4, Key.F5, Key.F6, Key.F7, Key.F8, Key.F9, Key.F10, Key.F11, Key.F12)
        .forEachIndexed { index, key -> put(key, "f${index + 1}") }
    put(Key.Enter, "enter")
    put(Key.NumPadEnter, "enter")
    put(Key.Tab, "tab")
    put(Key.Escape, "esc")
    put(Key.Backspace, "backspace")
    put(Key.Delete, "delete")
    put(Key.DirectionUp, "up")
    put(Key.DirectionDown, "down")
    put(Key.DirectionLeft, "left")
    put(Key.DirectionRight, "right")
    put(Key.MoveHome, "home")
    put(Key.MoveEnd, "end")
    put(Key.PageUp, "pageup")
    put(Key.PageDown, "pagedown")
    put(Key.VolumeUp, "volume-up")
    put(Key.VolumeDown, "volume-down")
}
