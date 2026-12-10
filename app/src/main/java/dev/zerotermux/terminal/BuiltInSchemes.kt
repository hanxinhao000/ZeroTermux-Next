package dev.zerotermux.terminal

import androidx.compose.ui.graphics.toArgb
import dev.zerotermux.plugins.PluginColorSchemeEntry
import dev.zerotermux.plugins.PluginTerminalColors

/**
 * Terminal color schemes that ship with the app, and the person's own. The default dark scheme
 * is the emulator's own palette and is selected by no key at all; the light one and the custom
 * one are chosen by keys no plugin can produce, because plugin keys are
 * "<plugin id>/<contribution id>" and plugin ids contain a dot.
 */
internal object BuiltInSchemes {
    const val LIGHT_KEY = "builtin/light"
    const val CUSTOM_KEY = "builtin/custom"

    val Dark = PluginTerminalColors(
        foreground = TerminalForeground.toArgb(),
        background = TerminalBackground.toArgb(),
        cursor = null,
        ansi = TerminalAnsiColors.toList(),
    )

    /** Dark text on a near-white background, with an ANSI palette that stays readable on it. */
    val Light = PluginTerminalColors(
        foreground = 0xFF1F2328.toInt(),
        background = 0xFFFAFAFA.toInt(),
        cursor = 0xFF1F2328.toInt(),
        ansi = listOf(
            0xFF24292F, 0xFFCF222E, 0xFF116329, 0xFF7D4E00,
            0xFF0969DA, 0xFF8250DF, 0xFF1B7C83, 0xFF6E7781,
            0xFF57606A, 0xFFA40E26, 0xFF1A7F37, 0xFF633C01,
            0xFF218BFF, 0xFFA475F9, 0xFF3192AA, 0xFF8C959F,
        ).map { it.toInt() },
    )

    /**
     * The colors a selection stands for. A plugin scheme whose plugin was disabled or removed,
     * or custom colors never set, fall back to the dark default the emulator starts with.
     */
    fun resolve(
        selection: String?,
        pluginSchemes: List<PluginColorSchemeEntry>,
        custom: PluginTerminalColors?,
    ): PluginTerminalColors = when (selection) {
        null -> Dark
        LIGHT_KEY -> Light
        CUSTOM_KEY -> custom ?: Dark
        else -> pluginSchemes.firstOrNull { it.key == selection }?.colors ?: Dark
    }
}
