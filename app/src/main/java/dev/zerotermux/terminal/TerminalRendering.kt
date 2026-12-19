package dev.zerotermux.terminal

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.connectbot.terminal.TerminalCursorShape
import org.connectbot.terminal.TerminalDecorations

/**
 * Everything adjustable about how a session's terminal is drawn, in one place, for the renderer
 * choices and decorations a plugin region will fill. Two parameters already belong to the
 * terminal settings and are not repeated here: the font size (the setting and pinch, given to
 * [TerminalSurface] directly) and cursor blinking (the setting [CursorBlinkFilter] applies before
 * output reaches the emulator, since termlib has no blink property).
 *
 * Nothing here changes the emulator: the bytes, the cells and everything read from them (the
 * assistant, MCP, the remote web page, copying, the screen reader) stay the real output. The
 * defaults are how the terminal has always looked.
 */
internal data class TerminalRendering(
    /** The shape the cursor is drawn in whatever the program asks for; null follows the program. */
    val cursorShape: TerminalCursorShape? = null,
    /** Space between the cells and the bars and screen edges around them, in the terminal's color. */
    val padding: Dp = DEFAULT_PADDING,
    /** Whether a scroll position bar shows while the view is in history. */
    val scrollbar: Boolean = false,
    /** Links, highlights and prompt marks drawn over the output. */
    val decorations: TerminalDecorations = TerminalDecorations.None,
) {
    companion object {
        /** termlib draws the first cell flush with its bounds; this keeps text off the bars and edges. */
        val DEFAULT_PADDING = 4.dp

        /** Paddings a rendering may choose, in dp. */
        val PADDING_RANGE = 0..24
    }
}
