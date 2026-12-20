package dev.zerotermux.terminal

import java.io.File

/**
 * What `colors.properties` and `font.ttf` add to the terminal view beyond the 16 ANSI colors:
 * the cursor color, the replaced entries of the 256-color palette and a font file. Pure data so
 * the screens in the package root can use it; reading the files is `terminal/data/TermuxViewStyleFile`
 * until the style reload (TP-STYLE) takes that over behind the same type.
 */
data class TermuxViewStyle(
    /** ARGB of the `cursor` key; null keeps the inverted-cell cursor. */
    val cursorColor: Int? = null,
    /** ARGB by palette index, only indexes 16 to 255 that the file names. */
    val palette: Map<Int, Int> = emptyMap(),
    /** `~/.termux/font.ttf` on the host when it exists and is not empty. */
    val fontFile: File? = null,
    /** Modification time of [fontFile], so a replaced font is loaded again. */
    val fontStamp: Long = 0L,
)

/** Everything a Termux environment's files say about one terminal view. */
data class TermuxSessionView(
    val properties: TermuxProperties = TermuxProperties(),
    val style: TermuxViewStyle = TermuxViewStyle(),
)

/** Color parsing and palette building for the Termux colors file, as the official `TerminalColors.parse`. */
internal object TermuxViewColors {
    const val CURSOR_KEY = "cursor"
    private const val COLOR_PREFIX = "color"
    private const val CUBE_START = 16
    private const val GRAY_START = 232
    private val CUBE_LEVELS = intArrayOf(0, 0x5F, 0x87, 0xAF, 0xD7, 0xFF)

    /**
     * `#rgb` up to `#rrrrggggbbbb` and `rgb:r/g/b` up to four digits a component, scaled to eight
     * bits like the official parser; null for anything else.
     */
    fun parse(value: String): Int? {
        val text = value.trim()
        val initial: Int
        val between: Int
        when {
            text.startsWith("#") -> { initial = 1; between = 0 }
            text.startsWith("rgb:") -> { initial = 4; between = 1 }
            else -> return null
        }
        val digits = text.length - initial - 2 * between
        if (digits <= 0 || digits % 3 != 0) return null
        val width = digits / 3
        if (width !in 1..4) return null
        val scale = 255.0 / (Math.pow(2.0, width * 4.0) - 1)
        var at = initial
        val parts = IntArray(3)
        for (i in 0 until 3) {
            val part = text.substring(at, at + width)
            val number = part.toIntOrNull(16) ?: return null
            if (part.any { !Character.isLetterOrDigit(it) }) return null
            parts[i] = (number * scale).toInt()
            at += width + between
        }
        if (at - between != text.length) return null
        return (0xFF shl 24) or (parts[0] shl 16) or (parts[1] shl 8) or parts[2]
    }

    /**
     * The cursor color and the palette entries 16 to 255 of a colors file's properties. A bad
     * color value or an index outside 16..255 is skipped here: the 16 ANSI colors and the
     * foreground and background are the color scheme's business, not the view's.
     */
    fun fromProperties(properties: Map<String, String>): TermuxViewStyle {
        val cursor = properties[CURSOR_KEY]?.let(::parse)
        val palette = LinkedHashMap<Int, Int>()
        for ((key, value) in properties) {
            if (!key.startsWith(COLOR_PREFIX)) continue
            val index = key.removePrefix(COLOR_PREFIX).toIntOrNull() ?: continue
            if (index !in CUBE_START..255) continue
            palette[index] = parse(value) ?: continue
        }
        return TermuxViewStyle(cursorColor = cursor, palette = palette)
    }

    /** xterm's color [index] 16 to 255 as libvterm builds it, the base the file's entries replace. */
    fun xtermColor(index: Int): Int {
        require(index in CUBE_START..255)
        if (index >= GRAY_START) {
            val level = 8 + (index - GRAY_START) * 10
            return (0xFF shl 24) or (level shl 16) or (level shl 8) or level
        }
        val cube = index - CUBE_START
        return (0xFF shl 24) or
            (CUBE_LEVELS[cube / 36] shl 16) or (CUBE_LEVELS[cube / 6 % 6] shl 8) or CUBE_LEVELS[cube % 6]
    }

    /**
     * The palette to give the emulator: the 16 ANSI colors alone when the file replaces nothing,
     * otherwise all 256 with the file's entries over xterm's own, since libvterm takes entries
     * above 15 as a whole range.
     */
    fun palette(ansi: List<Int>, style: TermuxViewStyle?): IntArray {
        if (style == null || style.palette.isEmpty()) return ansi.toIntArray()
        val all = IntArray(256)
        for (i in 0 until 16) all[i] = ansi[i]
        for (i in CUBE_START..255) all[i] = style.palette[i] ?: xtermColor(i)
        return all
    }
}
