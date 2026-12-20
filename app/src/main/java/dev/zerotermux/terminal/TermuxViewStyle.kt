package dev.zerotermux.terminal

import dev.zerotermux.runtime.TermuxProperties
import java.io.File

/**
 * What `colors.properties` and `font.ttf` add to the terminal view beyond the 16 ANSI colors:
 * the cursor color, the replaced entries of the 256-color palette and a font file. Pure data so
 * the screens in the package root can use it; reading the files is `terminal/data/TermuxStyleFiles`
 * what [TermuxStyle] read is handed over by [toSessionView].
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

/** Palette building for the entries 16 to 255 of the Termux colors file (parsing is [parseTermuxColor]). */
internal object TermuxViewColors {
    private const val CUBE_START = 16
    private const val GRAY_START = 232
    private val CUBE_LEVELS = intArrayOf(0, 0x5F, 0x87, 0xAF, 0xD7, 0xFF)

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
     * The palette to give the emulator. A Termux session always gets all 256 entries, the file's
     * over xterm's own, because libvterm keeps what the host set above entry 15: after the file
     * drops a color, only writing xterm's value back restores it. Other sessions get the 16 ANSI
     * colors alone.
     */
    fun palette(ansi: List<Int>, style: TermuxViewStyle?): IntArray {
        if (style == null) return ansi.toIntArray()
        val all = IntArray(256)
        for (i in 0 until 16) all[i] = ansi[i]
        for (i in CUBE_START..255) all[i] = style.palette[i] ?: xtermColor(i)
        return all
    }
}

/**
 * The view of one Termux environment from what [TermuxStyle] read: the properties as they are,
 * the cursor and the palette entries above the 16 ANSI colors (those and the foreground and
 * background go through the color scheme), and the font file with [fontStamp] as its change time.
 */
fun TermuxStyle.toSessionView(fontStamp: Long = 0L): TermuxSessionView = TermuxSessionView(
    properties = properties,
    style = TermuxViewStyle(
        cursorColor = colors?.cursor,
        palette = colors?.palette.orEmpty().filterKeys { it in 16..255 },
        fontFile = fontPath?.let(::File),
        fontStamp = fontStamp,
    ),
)
