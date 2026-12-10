package dev.zerotermux.terminal

import org.connectbot.terminal.TerminalEmulator

/**
 * termlib 0.4.0 keeps 1000 lines of scrollback and offers no setting for it: the emulator builds
 * its `ScrollbackHistory(1000)` in its constructor. The person's choice is put in place by
 * replacing that history, through reflection, right after the emulator is created and before it
 * has received any output. TermlibScrollbackTest checks the field and constructor against the
 * termlib on the classpath, so an upgrade that changes them fails the build instead of quietly
 * going back to 1000 lines; the release build keeps both names (proguard-rules.pro,
 * checkMinifiedMapping).
 */
internal object TermlibScrollback {
    private const val EMULATOR = "org.connectbot.terminal.TerminalEmulatorImpl"
    private const val HISTORY = "org.connectbot.terminal.ScrollbackHistory"

    private val field by lazy {
        Class.forName(EMULATOR).getDeclaredField("scrollback").apply { isAccessible = true }
    }
    private val history by lazy {
        Class.forName(HISTORY).getDeclaredConstructor(Int::class.javaPrimitiveType).apply { isAccessible = true }
    }

    /** Gives a freshly created [emulator] room for [lines] lines of scrollback. */
    fun set(emulator: TerminalEmulator, lines: Int) {
        field.set(emulator, history.newInstance(lines))
    }
}
