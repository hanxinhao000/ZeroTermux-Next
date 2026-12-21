package dev.zerotermux.terminal

import androidx.compose.ui.graphics.Color
import org.connectbot.terminal.TerminalDecorationStyle

/** The host's own look for each decoration style a rule can name, shared by every source of rules. */
internal object DecorationLooks {
    /** A marker-pen yellow translucent enough for the text's own color to read. */
    val HIGHLIGHT = Color(0x59FFD54F)

    /** A calm accent on the always-dark terminal. */
    val PROMPT_MARK = Color(0xFF7FB6FF)

    /** The look of a `link`, `highlight` or `underline` rule; null for any other name, `marker` included. */
    fun of(style: String): TerminalDecorationStyle? = when (style) {
        "link", "underline" -> TerminalDecorationStyle(underline = true)
        "highlight" -> TerminalDecorationStyle(background = HIGHLIGHT)
        else -> null
    }
}
