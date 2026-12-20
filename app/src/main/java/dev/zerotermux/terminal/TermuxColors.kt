package dev.zerotermux.terminal

import java.util.Properties

/**
 * What `~/.termux/colors.properties` sets, as ARGB ints. Only what the file names is present:
 * the terminal settings supply the rest (doc/runtime.md, "Termux style files").
 *
 * [palette] holds colors 0 to 255; [cursor] is the file's own `cursor`, or, when the file sets a
 * background but no cursor, the black or white official Termux derives from that background's
 * perceived brightness so the cursor stays visible.
 */
data class TermuxColors(
    val foreground: Int? = null,
    val background: Int? = null,
    val cursor: Int? = null,
    val palette: Map<Int, Int> = emptyMap(),
)

sealed interface TermuxColorsResult {
    data class Valid(val colors: TermuxColors) : TermuxColorsResult

    /** The file is rejected as a whole; [property] names the first offending key. */
    data class Invalid(val property: String) : TermuxColorsResult
}

/**
 * The official `TerminalColors.parse`: `#RGB`, `#RRGGBB`, `#RRRGGGBBB`, `#RRRRGGGGBBBB`, or
 * `rgb:r/g/b` with one to four hex digits per component, scaled to 8 bits. Null where the
 * official function returns 0 (anything malformed).
 */
fun parseTermuxColor(text: String): Int? {
    if (text.isEmpty()) return null
    val skipInitial: Int
    val skipBetween: Int
    when {
        text[0] == '#' -> { skipInitial = 1; skipBetween = 0 }
        text.startsWith("rgb:") -> { skipInitial = 4; skipBetween = 1 }
        else -> return null
    }
    val charsForColors = text.length - skipInitial - 2 * skipBetween
    if (charsForColors % 3 != 0) return null
    val componentLength = charsForColors / 3
    val mult = 255 / (Math.pow(2.0, componentLength * 4.0) - 1)
    try {
        var position = skipInitial
        val rText = text.substring(position, position + componentLength)
        position += componentLength + skipBetween
        val gText = text.substring(position, position + componentLength)
        position += componentLength + skipBetween
        val bText = text.substring(position, position + componentLength)
        val r = ((rText.toIntOrNull(16) ?: return null) * mult).toInt()
        val g = ((gText.toIntOrNull(16) ?: return null) * mult).toInt()
        val b = ((bText.toIntOrNull(16) ?: return null) * mult).toInt()
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    } catch (e: IndexOutOfBoundsException) {
        return null
    }
}

/**
 * The keys of the official `TerminalColorScheme.updateWith`: `foreground`, `background`,
 * `cursor` and `color<N>`. Official indexes its 259-entry array directly, so `color256`
 * and `color257` are the default foreground and background, `color258` the cursor slot; anything outside
 * that array, any other key, and any value that does not parse is an error. Official applies the
 * entries before the bad one in hash order; here the whole file is rejected so the outcome does
 * not depend on iteration order.
 */
fun parseTermuxColors(properties: Properties): TermuxColorsResult {
    var foreground: Int? = null
    var background: Int? = null
    var cursor: Int? = null
    val palette = sortedMapOf<Int, Int>()
    for (key in properties.stringPropertyNames().sorted()) {
        val value = parseTermuxColor(properties.getProperty(key)) ?: return TermuxColorsResult.Invalid(key)
        when {
            key == "foreground" -> foreground = value
            key == "background" -> background = value
            key == "cursor" -> cursor = value
            key.startsWith("color") -> {
                val index = key.substring(5).toIntOrNull() ?: return TermuxColorsResult.Invalid(key)
                when (index) {
                    in 0..255 -> palette[index] = value
                    256 -> foreground = value
                    257 -> background = value
                    // Official's array slot for the cursor, which it then overwrites from the background
                    // unless `cursor` is set; accepted so such a file is not rejected, and without effect.
                    258 -> Unit
                    else -> return TermuxColorsResult.Invalid(key)
                }
            }
            else -> return TermuxColorsResult.Invalid(key)
        }
    }
    val derivedCursor = if (cursor == null && background != null) cursorFor(background) else cursor
    return TermuxColorsResult.Valid(TermuxColors(foreground, background, derivedCursor, palette))
}

/** The official `setCursorColorForBackground`: white on a dark background, black on a light one. */
internal fun cursorFor(background: Int): Int {
    val r = (background shr 16) and 0xFF
    val g = (background shr 8) and 0xFF
    val b = background and 0xFF
    val brightness = Math.floor(Math.sqrt(r * r * 0.241 + g * g * 0.691 + b * b * 0.068)).toInt()
    return if (brightness < 130) -1 else 0xFF000000.toInt()
}
