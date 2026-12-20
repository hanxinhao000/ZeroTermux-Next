package dev.zerotermux.terminal

/**
 * One key of the extra keys bar as Termux's `extra-keys` matrix defines it (termux-app e61a5be,
 * `ExtraKeyButton`). A plain key has one name in [keys]; a macro lists its keys in order, and a
 * modifier name (CTRL, ALT, SHIFT, FN) in a macro applies to the key after it.
 */
data class TermuxExtraKey(
    /** Key names after alias resolution, such as `ESC`, `UP` or a single character. */
    val keys: List<String>,
    /** The label drawn on the key: the file's own display, or the style's display for the key. */
    val display: String,
    val macro: Boolean = false,
    /** The key a swipe up on this key sends, when the file gives one; null otherwise. */
    val popup: TermuxExtraKey? = null,
) {
    /** The keys joined by one space, the form Termux's key names take in a macro. */
    val key: String get() = keys.joinToString(" ")

    companion object {
        /** A key the bar draws as it is named, such as a plugin layout's label. */
        fun plain(label: String): TermuxExtraKey = TermuxExtraKey(keys = listOf(label), display = label)
    }
}

/**
 * The `extra-keys-style` values. Each one picks which keys show as symbols; `default` is used for
 * any value the file does not name, as Termux does.
 */
enum class TermuxExtraKeysStyle(val value: String) {
    Default("default"),
    ArrowsOnly("arrows-only"),
    ArrowsAll("arrows-all"),
    All("all"),
    None("none");

    companion object {
        fun parse(value: String?): TermuxExtraKeysStyle = entries.firstOrNull { it.value == value } ?: Default
    }
}

/** The display symbols of Termux's extra keys, by key name (termux-app `ExtraKeysConstants`). */
internal object TermuxExtraKeyDisplays {
    private val classicArrows = mapOf("LEFT" to "←", "RIGHT" to "→", "UP" to "↑", "DOWN" to "↓")
    private val wellKnown = mapOf(
        "ENTER" to "↲", "TAB" to "↹", "BKSP" to "⌫", "DEL" to "⌦",
        "DRAWER" to "☰", "KEYBOARD" to "⌨", "PASTE" to "⎘", "SCROLL" to "⇳",
    )
    private val lessKnown = mapOf("HOME" to "⇱", "END" to "⇲", "PGUP" to "⇑", "PGDN" to "⇓")
    private val nicer = mapOf("-" to "―")
    private val notKnownIso = mapOf("CTRL" to "⎈", "ALT" to "⎇", "ESC" to "⎋")

    /** The symbols one style shows; a style that names no symbol shows the key name. */
    fun forStyle(style: TermuxExtraKeysStyle): Map<String, String> = when (style) {
        TermuxExtraKeysStyle.Default -> classicArrows + wellKnown + nicer
        TermuxExtraKeysStyle.ArrowsOnly -> classicArrows + nicer
        TermuxExtraKeysStyle.ArrowsAll -> classicArrows + wellKnown + lessKnown + nicer
        TermuxExtraKeysStyle.All -> classicArrows + wellKnown + lessKnown + nicer + notKnownIso
        TermuxExtraKeysStyle.None -> emptyMap()
    }

    /** The spellings Termux accepts in place of a key name, mapped to the name. */
    val aliases: Map<String, String> = mapOf(
        "ESCAPE" to "ESC", "CONTROL" to "CTRL", "SHFT" to "SHIFT", "RETURN" to "ENTER",
        "FUNCTION" to "FN", "LT" to "LEFT", "RT" to "RIGHT", "DN" to "DOWN",
        "PAGEUP" to "PGUP", "PAGE_UP" to "PGUP", "PAGE UP" to "PGUP", "PAGE-UP" to "PGUP",
        "PAGEDOWN" to "PGDN", "PAGE_DOWN" to "PGDN", "PAGE-DOWN" to "PGDN",
        "DELETE" to "DEL", "BACKSPACE" to "BKSP", "BACKSLASH" to "\\", "QUOTE" to "\"",
        "APOSTROPHE" to "'",
    )
}

