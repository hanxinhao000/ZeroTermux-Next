package dev.zerotermux.terminal.data

import dev.zerotermux.terminal.TermuxViewColors
import dev.zerotermux.terminal.TermuxViewStyle
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.Properties

private const val COLORS_FILE = ".termux/colors.properties"
private const val FONT_FILE = ".termux/font.ttf"

/**
 * Reads what `~/.termux/colors.properties` and `~/.termux/font.ttf` add to the terminal view
 * ([TermuxViewStyle]), from disk on every call. A colors file that cannot be read or parsed adds
 * nothing, as the official loader logs and keeps the current colors; a font file counts only when
 * it is a regular, non-empty file. [homeDir] is the host directory bound at the Termux home.
 */
fun readTermuxViewStyle(homeDir: File): TermuxViewStyle {
    val colors = File(homeDir, COLORS_FILE)
    val fromColors = if (colors.isFile && colors.canRead()) {
        val properties = Properties()
        try {
            colors.inputStream().use { properties.load(InputStreamReader(it, StandardCharsets.UTF_8)) }
            TermuxViewColors.fromProperties(properties.stringPropertyNames().associateWith { properties.getProperty(it) })
        } catch (_: IOException) {
            TermuxViewStyle()
        } catch (_: IllegalArgumentException) {
            // Properties.load rejects a malformed \u escape.
            TermuxViewStyle()
        }
    } else {
        TermuxViewStyle()
    }
    val font = File(homeDir, FONT_FILE)
    return if (font.isFile && font.length() > 0) fromColors.copy(fontFile = font, fontStamp = font.lastModified()) else fromColors
}
