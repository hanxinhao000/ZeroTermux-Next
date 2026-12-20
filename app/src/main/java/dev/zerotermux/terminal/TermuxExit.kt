package dev.zerotermux.terminal

/** The official `MAX_SESSIONS` of `TermuxTerminalSessionActivityClient`: sessions one Termux environment may have open. */
const val TERMUX_MAX_SESSIONS = 8

/**
 * The line official `TerminalSession` prints into the emulator when the shell ends:
 * `[Process completed - press Enter]` after a clean exit, `(code N)` after a non-zero one and
 * `(signal N)` when a signal killed it. [code] is the process's own exit code and [signal] the
 * terminating signal, null for a normal exit; a killed process has no meaningful code.
 */
fun termuxExitBanner(code: Int, signal: Int?): String {
    val detail = when {
        signal != null -> " (signal $signal)"
        code > 0 -> " (code $code)"
        else -> ""
    }
    return "\r\n[Process completed$detail - press Enter]"
}

/**
 * Whether a finished Termux session closes itself: official auto-closes on exit status 0 or
 * 130 only, and a signal death is a negative status there, so it never matches.
 */
fun termuxClosesOnExit(code: Int, signal: Int?): Boolean = signal == null && (code == 0 || code == 130)

/** Whether another session may open in a Termux environment that has [count] of them. */
fun termuxMaySpawnSession(count: Int): Boolean = count < TERMUX_MAX_SESSIONS
