package dev.zerotermux.plugins

/**
 * A terminal color scheme parsed from a colorSchemes contribution's data file.
 * Colors are ARGB ints; [ansi] holds the 16 ANSI colors in index order.
 */
internal data class PluginTerminalColors(
    val foreground: Int,
    val background: Int,
    val cursor: Int?,
    val ansi: List<Int>,
)

/** One selectable terminal color scheme and where it came from. */
internal data class PluginColorSchemeEntry(
    val pluginId: String,
    val contributionId: String,
    val name: LocalizedText,
    val colors: PluginTerminalColors,
) {
    /** The selection key stored in preferences: "<plugin id>/<contribution id>". */
    val key: String get() = "$pluginId/$contributionId"
}

/**
 * One selectable extra-keys layout and where it came from. Rows hold key labels in
 * the plugin key format: built-in key names, "CTRL+x"/"ALT+x" combinations,
 * single characters and literal text snippets.
 */
internal data class PluginKeyLayoutEntry(
    val pluginId: String,
    val contributionId: String,
    val name: LocalizedText,
    val rows: List<List<String>>,
) {
    val key: String get() = "$pluginId/$contributionId"
}

/**
 * Selection key of the extra-keys layout read from an environment's `.termux` config.
 * It uses the same `builtin/` prefix as the built-in color schemes' keys; a plugin
 * contribution could only collide by being literally named "builtin/termux-config".
 */
internal const val TERMUX_CONFIG_LAYOUT_KEY = "builtin/termux-config"

/**
 * Terminal font sizes in sp the Appearance page and the pinch gesture can set. They sit with the
 * other terminal look types here, where the store, the terminal and the settings pages all reach.
 */
internal val TERMINAL_FONT_SIZES = 8..28
internal const val DEFAULT_TERMINAL_FONT_SIZE = 13

/** Scrollback lengths the terminal settings offer, in lines; 1000 is termlib's own and the default. */
internal val SCROLLBACK_CHOICES = listOf(500, 1000, 2000, 5000, 10000)
internal const val DEFAULT_SCROLLBACK_LINES = 1000
