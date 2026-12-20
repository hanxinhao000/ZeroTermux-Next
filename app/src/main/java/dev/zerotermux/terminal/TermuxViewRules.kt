package dev.zerotermux.terminal

import dev.zerotermux.runtime.TermuxBell
import dev.zerotermux.runtime.TermuxCursorStyle
import dev.zerotermux.runtime.TermuxNightMode
import dev.zerotermux.runtime.TermuxProperties
import dev.zerotermux.runtime.TermuxPropertyKeys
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

    /** The file's value for [key] when the file writes it, null otherwise (the app keeps its own). */
    private fun <T> explicit(properties: TermuxProperties?, key: String, value: (TermuxProperties) -> T): T? =
        properties?.takeIf { key in it.explicitKeys }?.let(value)

    /** Horizontal and vertical margin: each axis follows the file only when the file writes its key. */
    fun margins(properties: TermuxProperties?, default: Dp): Pair<Dp, Dp> = Pair(
        explicit(properties, TermuxPropertyKeys.TERMINAL_MARGIN_HORIZONTAL) { horizontalMargin(it) } ?: default,
        explicit(properties, TermuxPropertyKeys.TERMINAL_MARGIN_VERTICAL) { verticalMargin(it) } ?: default,
    )

    /** Whether the cursor blinks: the file's rate when it writes one, else the app's setting. */
    fun blinks(properties: TermuxProperties?, appBlink: Boolean): Boolean =
        explicit(properties, TermuxPropertyKeys.TERMINAL_CURSOR_BLINK_RATE) { cursorBlinks(it.terminalCursorBlinkRate) }
            ?: appBlink

    /** One blink phase: the file's rate when it names one, else termlib's own 500 ms. */
    fun blinkIntervalMs(properties: TermuxProperties?, default: Long): Long =
        explicit(properties, TermuxPropertyKeys.TERMINAL_CURSOR_BLINK_RATE) { it.terminalCursorBlinkRate }
            ?.takeIf { it != 0 }?.toLong() ?: default

    /** Scrollback rows a new session gets: the file's value when it writes one, else the app's. */
    fun scrollback(properties: TermuxProperties?, appLines: Int): Int =
        explicit(properties, TermuxPropertyKeys.TERMINAL_TRANSCRIPT_ROWS) { scrollbackLines(it) } ?: appLines

    /** Whether a tap on a link opens it: the file's switch when it writes one, else the app's own behavior (on). */
    fun linkTapOpens(properties: TermuxProperties?): Boolean =
        explicit(properties, TermuxPropertyKeys.TERMINAL_ONCLICK_URL_OPEN) { opensUrlOnTap(it) } ?: true

    /** Whether the terminal page hides the system bars, `fullscreen` in the file. */
    fun fullscreen(properties: TermuxProperties?): Boolean = properties?.fullscreen == true

    /** The mode the page is forced into, or null to follow the app: only a file that writes `night-mode` forces one. */
    fun forcedDark(properties: TermuxProperties?): Boolean? =
        explicit(properties, TermuxPropertyKeys.NIGHT_MODE) { it.nightMode }?.let {
            when (it) {
                TermuxNightMode.True -> true
                TermuxNightMode.False -> false
                TermuxNightMode.System -> null
            }
        }

    /**
     * `CSI Ps SP q` for the cursor style: block, underline and bar are 1, 3 and 5 when blinking
     * and 2, 4 and 6 when steady (DECSCUSR).
     */
    fun cursorStyleSequence(style: TermuxCursorStyle, blink: Boolean): ByteArray {
        val steady = when (style) {
            TermuxCursorStyle.Block -> 2
            TermuxCursorStyle.Underline -> 4
            TermuxCursorStyle.Bar -> 6
        }
        return "\u001b[${if (blink) steady - 1 else steady} q".toByteArray()
    }

    /** The style the file sets, or null when it writes none and the program or default decides. */
    fun cursorStyle(properties: TermuxProperties?): TermuxCursorStyle? =
        explicit(properties, TermuxPropertyKeys.TERMINAL_CURSOR_STYLE) { it.terminalCursorStyle }

    /** What a BEL does in this session. */
    enum class BellEffect { Haptic, Vibrate, Beep, None }

    /**
     * The BEL effect: the file's `bell-character` when it writes one, otherwise the app's own
     * haptic tick when [appHaptic] is on and nothing when it is off.
     */
    fun bellEffect(properties: TermuxProperties?, appHaptic: Boolean): BellEffect =
        explicit(properties, TermuxPropertyKeys.BELL_CHARACTER) { it.bellCharacter }?.let {
            when (it) {
                TermuxBell.Vibrate -> BellEffect.Vibrate
                TermuxBell.Beep -> BellEffect.Beep
                TermuxBell.Ignore -> BellEffect.None
            }
        } ?: if (appHaptic) BellEffect.Haptic else BellEffect.None
}
