package dev.zerotermux.terminal.data

import dev.zerotermux.environment.data.readTermuxProperties
import dev.zerotermux.environment.data.termuxHomeDir
import dev.zerotermux.terminal.TermuxColorsResult
import dev.zerotermux.terminal.TermuxStyle
import dev.zerotermux.terminal.parseTermuxColors
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.Properties
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Reads `~/.termux/colors.properties`; null when the file is missing. Official reads only this
 * one path (no `~/.config` variant) and uses `isFile`, which follows links.
 */
internal fun readTermuxColors(homeDir: File): TermuxColorsResult? {
    val file = File(homeDir, ".termux/colors.properties")
    if (!file.isFile) return null
    val properties = Properties()
    try {
        file.inputStream().use { properties.load(InputStreamReader(it, StandardCharsets.UTF_8)) }
    } catch (e: IOException) {
        return TermuxColorsResult.Invalid(file.name)
    } catch (e: IllegalArgumentException) {
        // Properties.load rejects a malformed \u escape.
        return TermuxColorsResult.Invalid(file.name)
    }
    return parseTermuxColors(properties)
}

/** `~/.termux/font.ttf` when it exists and is not empty; otherwise the app's own font stays. */
internal fun termuxFontFile(homeDir: File): File? =
    File(homeDir, ".termux/font.ttf").takeIf { it.exists() && it.length() > 0 }

/** Reads the three style files of the Termux environment [id] under [filesDir]; always from disk. */
fun readTermuxStyle(filesDir: File, id: Long): TermuxStyle {
    val home = termuxHomeDir(filesDir, id)
    val colors = readTermuxColors(home)
    return TermuxStyle(
        properties = readTermuxProperties(filesDir, id),
        colors = (colors as? TermuxColorsResult.Valid)?.colors,
        colorsError = (colors as? TermuxColorsResult.Invalid)?.property,
        fontPath = termuxFontFile(home)?.absolutePath,
    )
}

/**
 * The count of `reload_style` broadcasts seen since the process started. Screens re-read the
 * style files whenever it changes; the number itself carries no meaning.
 */
internal object TermuxStyleReloads {
    private val counter = MutableStateFlow(0L)
    val revision: StateFlow<Long> = counter

    fun reload() {
        counter.value += 1
    }
}
