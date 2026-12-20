package dev.zerotermux.terminal

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * How termux.properties shapes the terminal view, as pure functions so the official rules are
 * unit-tested without a device. The page and the surface read these; nothing here draws.
 */
internal object TermuxViewRules {
    /** Vibration length for one BEL, as BellHandler.java in termux-app master. */
    const val BELL_VIBRATE_MS = 50L

    /** A BEL within this many milliseconds of the last one that rang is dropped. */
    const val BELL_MIN_INTERVAL_MS = 150L

    /** Whether a BEL at [nowMs] rings, given when the last one rang (null if never). */
    fun bellRings(lastRingMs: Long?, nowMs: Long): Boolean =
        lastRingMs == null || nowMs - lastRingMs >= BELL_MIN_INTERVAL_MS

    /** A value of `terminal-cursor-blink-rate` of 0 turns the blinking off. */
    fun cursorBlinks(blinkRateMs: Int): Boolean = blinkRateMs != 0

    /** The blink phase in milliseconds, for a blinking cursor. */
    fun cursorBlinkPhaseMs(blinkRateMs: Int): Long = blinkRateMs.toLong()

    fun horizontalMargin(properties: TermuxProperties): Dp = properties.terminalMarginHorizontal.dp

    fun verticalMargin(properties: TermuxProperties): Dp = properties.terminalMarginVertical.dp

    /** The lines of scrollback a session keeps; the value is already range checked by the parser. */
    fun scrollbackLines(properties: TermuxProperties): Int = properties.terminalTranscriptRows

    /** The night mode the page uses: `true` and `false` force it, `system` follows the device. */
    fun nightDark(properties: TermuxProperties, systemDark: Boolean): Boolean = when (properties.nightMode) {
        TermuxNightMode.True -> true
        TermuxNightMode.False -> false
        TermuxNightMode.System -> systemDark
    }

    /** Whether tapping a link in the terminal opens it; off by default, as in termux-app. */
    fun opensUrlOnTap(properties: TermuxProperties): Boolean = properties.terminalOnclickUrlOpen

    /** Whether switching the session shows its toast. */
    fun showsSessionChangeToast(properties: TermuxProperties): Boolean =
        !properties.disableTerminalSessionChangeToast

    /**
     * The value a setting takes: the file's value when the file writes that key, otherwise the
     * app's own setting (D3: only keys the file actually contains override the app).
     */
    fun <T> effective(properties: TermuxProperties, key: String, fromFile: T, fromApp: T): T =
        if (key in properties.explicitKeys) fromFile else fromApp
}
