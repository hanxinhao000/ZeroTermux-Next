package dev.zerotermux.terminal.data

import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.data.environmentHomeDir
import dev.zerotermux.environment.profileFor
import dev.zerotermux.plugins.PluginTerminalColors
import java.io.File
import java.nio.charset.Charset
import java.util.Properties
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Name of the per-environment directory holding Termux-style terminal configuration. */
internal const val TERMUX_DIR_NAME = ".termux"

internal const val TERMUX_PROPERTIES = "termux.properties"
internal const val TERMUX_COLORS = "colors.properties"
private const val EXTRA_KEYS = "extra-keys"
private const val ANSI_COLORS = 16

/**
 * One `.termux` item the app read but cannot apply. [name] is the key or property
 * name as the file writes it, for display; [file] is the file's name.
 */
internal data class TermuxConfigUnsupported(val file: String, val name: String)

/** A malformed file or entry; [line] is the 1-based line in [file] where it starts. */
internal data class TermuxConfigError(val file: String, val line: Int)

/**
 * What a `.termux` directory provided. [keyRows] and [colors] are null when the
 * corresponding file is absent, empty, or rejected for a format error; a rejected
 * file still contributes its entries to [unsupported] and [errors].
 */
internal data class TermuxConfig(
    val keyRows: List<List<String>>?,
    val colors: PluginTerminalColors?,
    val unsupported: List<TermuxConfigUnsupported>,
    val errors: List<TermuxConfigError>,
)

internal sealed interface TermuxConfigResult {
    /** Neither config file exists; the caller hides the load action. */
    data object NoConfig : TermuxConfigResult

    data class Loaded(val config: TermuxConfig) : TermuxConfigResult
}

/**
 * Whether [termuxDir] holds something to load: a colors file, or an `extra-keys` entry in
 * termux.properties. Termux's bootstrap ships a termux.properties that is all comments, so
 * the file existing says nothing; its entries are scanned, not parsed.
 */
internal fun hasTermuxConfig(termuxDir: File): Boolean {
    if (File(termuxDir, TERMUX_COLORS).isFile) return true
    val properties = File(termuxDir, TERMUX_PROPERTIES)
    return properties.isFile && propertyEntries(properties, Charsets.UTF_8).any { it.key == EXTRA_KEYS }
}

/**
 * The `.termux` directory of [environment] as a host [File]: the session user's home —
 * the same one `environmentHomeDir` resolves for document access — plus `.termux`.
 * Null when the environment has no files on this device (AVF) or no home yet.
 */
internal fun termuxConfigDir(
    filesDir: File,
    environment: LinuxEnvironment,
    profiles: List<RuntimeProfile>,
): File? {
    // Same effective fake-root answer environmentLaunchSpec and the documents provider use:
    // a missing profile means fake root, so the session home is /root inside the rootfs.
    val fakeRoot = profiles.profileFor(environment)?.fakeRoot != false
    return environmentHomeDir(filesDir, environment, fakeRoot)?.let { File(it, TERMUX_DIR_NAME) }
}

/**
 * Reads the Termux terminal configuration under [termuxDir] (its `$HOME/.termux`).
 *
 * `extra-keys` becomes key rows in the app's key-label format and `colors.properties`
 * becomes a full palette with gaps filled from [currentColors], the scheme in effect.
 * Features the app has no equivalent for — `popup`, `macro`, `display`, the SHIFT/FN
 * modifiers and the KEYBOARD/DRAWER/PASTE/SCROLL keys, the cursor color and ANSI colors
 * past 15 — are listed in [TermuxConfig.unsupported] rather than dropped silently. A
 * format error rejects only the file it sits in and is reported with its line number.
 *
 * @throws java.io.IOException when a file cannot be read
 */
internal fun readTermuxConfig(termuxDir: File, currentColors: PluginTerminalColors): TermuxConfigResult {
    val propertiesFile = File(termuxDir, TERMUX_PROPERTIES)
    val colorsFile = File(termuxDir, TERMUX_COLORS)
    if (!propertiesFile.isFile && !colorsFile.isFile) return TermuxConfigResult.NoConfig
    val unsupported = linkedSetOf<TermuxConfigUnsupported>()
    val errors = mutableListOf<TermuxConfigError>()
    val keyRows = if (propertiesFile.isFile) parseExtraKeys(propertiesFile, unsupported, errors) else null
    val colors = if (colorsFile.isFile) parseColors(colorsFile, currentColors, unsupported, errors) else null
    return TermuxConfigResult.Loaded(TermuxConfig(keyRows, colors, unsupported.toList(), errors))
}

// region termux.properties / extra-keys

private fun parseExtraKeys(
    file: File,
    unsupported: MutableSet<TermuxConfigUnsupported>,
    errors: MutableList<TermuxConfigError>,
): List<List<String>>? {
    // termux.properties is UTF-8, like TermuxSharedProperties.
    val entry = propertyEntries(file, Charsets.UTF_8).lastOrNull { it.key == EXTRA_KEYS } ?: return null
    if (entry.value.isBlank()) return null
    val rowsJson = try {
        JSONArray(entry.value)
    } catch (e: JSONException) {
        errors += TermuxConfigError(TERMUX_PROPERTIES, entry.line)
        return null
    }
    val rows = mutableListOf<List<String>>()
    try {
        for (i in 0 until rowsJson.length()) {
            val rowJson = rowsJson.getJSONArray(i)
            val row = mutableListOf<String>()
            for (j in 0 until rowJson.length()) {
                parseKeyButton(rowJson.get(j), unsupported)?.let { row += it }
            }
            if (row.isNotEmpty()) rows += row
        }
    } catch (e: JSONException) {
        errors += TermuxConfigError(TERMUX_PROPERTIES, entry.line)
        return null
    }
    return rows
}

/**
 * One extra-keys element: a key name, or an object with `key`/`macro` plus the
 * unsupported `display`/`popup` members. Returns the app label, or null for a
 * button the app cannot represent. Mirrors ExtraKeyButton's validation: exactly
 * one of `key` or `macro` is required.
 */
private fun parseKeyButton(element: Any, unsupported: MutableSet<TermuxConfigUnsupported>): String? {
    val config = when (element) {
        is String -> JSONObject().put("key", element)
        is JSONObject -> element
        else -> throw JSONException("extra key must be a string or an object")
    }
    val hasKey = config.has("key") && !config.isNull("key")
    val hasMacro = config.has("macro") && !config.isNull("macro")
    if (hasKey == hasMacro) throw JSONException("extra key needs exactly one of key or macro")
    for (feature in listOf("macro", "popup", "display")) {
        if (config.has(feature) && !config.isNull(feature)) {
            unsupported += TermuxConfigUnsupported(TERMUX_PROPERTIES, feature)
        }
    }
    if (hasMacro) return null
    val name = config.get("key").toString()
    if (name.isEmpty()) throw JSONException("extra key name is empty")
    return mapKeyName(TERMUX_KEY_ALIASES[name] ?: name, unsupported)
}

/**
 * Termux name to app label. The arrow keys take the display form the app's own
 * layouts use; Termux's SpecialButtons the app lacks (SHIFT/FN) and its app-level
 * actions have no app equivalent and are reported. Everything else — CTRL/ALT,
 * function and named keys, single characters and unknown names — passes through as
 * a label the key dispatcher already handles.
 */
private fun mapKeyName(name: String, unsupported: MutableSet<TermuxConfigUnsupported>): String? = when (name) {
    "UP" -> "↑"
    "DOWN" -> "↓"
    "LEFT" -> "←"
    "RIGHT" -> "→"
    " " -> "SPACE"
    "KEYBOARD", "DRAWER", "PASTE", "SCROLL", "SHIFT", "FN" -> {
        unsupported += TermuxConfigUnsupported(TERMUX_PROPERTIES, name)
        null
    }
    else -> name
}

/**
 * Termux's CONTROL_CHARS_ALIASES: names the extra-keys parser accepts as aliases
 * for the canonical key names.
 */
private val TERMUX_KEY_ALIASES = mapOf(
    "ESCAPE" to "ESC",
    "CONTROL" to "CTRL",
    "SHFT" to "SHIFT",
    "RETURN" to "ENTER",
    "FUNCTION" to "FN",
    "LT" to "LEFT",
    "RT" to "RIGHT",
    "DN" to "DOWN",
    "PAGEUP" to "PGUP",
    "PAGE_UP" to "PGUP",
    "PAGE UP" to "PGUP",
    "PAGE-UP" to "PGUP",
    "PAGEDOWN" to "PGDN",
    "PAGE_DOWN" to "PGDN",
    "PAGE-DOWN" to "PGDN",
    "DELETE" to "DEL",
    "BACKSPACE" to "BKSP",
    "BACKSLASH" to "\\",
    "QUOTE" to "\"",
    "APOSTROPHE" to "'",
)

// endregion

// region colors.properties

private fun parseColors(
    file: File,
    current: PluginTerminalColors,
    unsupported: MutableSet<TermuxConfigUnsupported>,
    errors: MutableList<TermuxConfigError>,
): PluginTerminalColors? {
    // colors.properties goes through a plain Properties load, i.e. ISO-8859-1.
    val entries = propertyEntries(file, Charsets.ISO_8859_1)
    if (entries.isEmpty()) return null
    var foreground: Int? = null
    var background: Int? = null
    val ansi = arrayOfNulls<Int>(ANSI_COLORS)
    var applied = false
    var malformed = false
    for (entry in entries) {
        val key = entry.key
        when {
            key == "foreground" || key == "background" -> {
                val color = parseTermuxColor(entry.value)
                if (color == null) {
                    errors += TermuxConfigError(TERMUX_COLORS, entry.line)
                    malformed = true
                } else {
                    if (key == "foreground") foreground = color else background = color
                    applied = true
                }
            }
            // termlib draws the cursor in the text color, so a cursor entry is read
            // but never applied; its value is still validated like Termux does.
            key == "cursor" -> {
                if (parseTermuxColor(entry.value) == null) {
                    errors += TermuxConfigError(TERMUX_COLORS, entry.line)
                    malformed = true
                } else {
                    unsupported += TermuxConfigUnsupported(TERMUX_COLORS, key)
                }
            }
            key.startsWith("color") -> {
                val index = key.substring("color".length).toIntOrNull()
                val color = parseTermuxColor(entry.value)
                when {
                    // Termux's palette has 256 entries; past them the index falls off the
                    // scheme and Termux rejects the file, so it is an error here too.
                    index == null || index < 0 || index > 255 || color == null -> {
                        errors += TermuxConfigError(TERMUX_COLORS, entry.line)
                        malformed = true
                    }
                    index < ANSI_COLORS -> {
                        ansi[index] = color
                        applied = true
                    }
                    else -> unsupported += TermuxConfigUnsupported(TERMUX_COLORS, key)
                }
            }
            else -> {
                errors += TermuxConfigError(TERMUX_COLORS, entry.line)
                malformed = true
            }
        }
    }
    if (malformed || !applied) return null
    return PluginTerminalColors(
        foreground = foreground ?: current.foreground,
        background = background ?: current.background,
        cursor = current.cursor,
        ansi = List(ANSI_COLORS) { ansi[it] ?: current.ansi[it] },
    )
}

/**
 * Termux's TerminalColors.parse: `#` followed by three equal groups of 1–4 hex
 * digits (#RGB, #RRGGBB, #RRRGGGBBB, #RRRRGGGGBBBB), or `rgb:` with `/`-separated
 * hex components of the same lengths, scaled to 0–255. Returns an opaque ARGB
 * int, or null where Termux returns 0.
 */
private fun parseTermuxColor(text: String): Int? {
    return try {
        val skipInitial: Int
        val skipBetween: Int
        if (text.isNotEmpty() && text[0] == '#') {
            skipInitial = 1
            skipBetween = 0
        } else if (text.startsWith("rgb:")) {
            skipInitial = 4
            skipBetween = 1
        } else {
            return null
        }
        val charsForColors = text.length - skipInitial - 2 * skipBetween
        if (charsForColors <= 0 || charsForColors % 3 != 0) return null
        val componentLength = charsForColors / 3
        val mult = 255.0 / (Math.pow(2.0, componentLength * 4.0) - 1)
        var pos = skipInitial
        fun component(): Int {
            val digits = text.substring(pos, pos + componentLength)
            pos += componentLength + skipBetween
            return (Integer.parseInt(digits, 16) * mult).toInt()
        }
        val red = component()
        val green = component()
        val blue = component()
        (0xFF shl 24) or (red shl 16) or (green shl 8) or blue
    } catch (e: NumberFormatException) {
        // Not hex digits: an invalid value, as Termux's TerminalColors.parse treats it.
        null
    }
}

// endregion

// region properties scanning

private class PropertyEntry(val key: String, val value: String, val line: Int)

/**
 * The file's effective properties with values from [Properties] (escapes and line
 * continuation included) and 1-based start lines for error reporting, ordered as
 * the entries appear. A repeated key keeps its last value, as Properties does.
 */
private fun propertyEntries(file: File, charset: Charset): List<PropertyEntry> {
    val props = Properties()
    file.inputStream().use { input -> input.reader(charset).use { props.load(it) } }
    val lines = propertyKeyLines(file, charset)
    return props.stringPropertyNames()
        .map { PropertyEntry(it, props.getProperty(it).orEmpty(), lines[it] ?: 1) }
        .sortedBy { it.line }
}

/** Maps each property key to the line its entry starts on; the last occurrence wins. */
private fun propertyKeyLines(file: File, charset: Charset): Map<String, Int> {
    val lines = LinkedHashMap<String, Int>()
    var number = 0
    var continued = false
    file.readLines(charset).forEach { raw ->
        number++
        if (!continued) propertyKey(raw)?.let { lines[it] = number }
        continued = endsWithContinuation(raw)
    }
    return lines
}

/**
 * The key of one physical properties line: the text before the first `=`, `:` or
 * whitespace, after leading whitespace. Comment and blank lines return null. Only
 * the first line of a continued entry reaches this, which is where keys live.
 */
private fun propertyKey(line: String): String? {
    var i = 0
    while (i < line.length && line[i].isWhitespace()) i++
    if (i >= line.length || line[i] == '#' || line[i] == '!') return null
    val start = i
    while (i < line.length && line[i] != '=' && line[i] != ':' && !line[i].isWhitespace()) i++
    return line.substring(start, i)
}

/** A properties entry continues when its line ends in an odd number of backslashes. */
private fun endsWithContinuation(line: String): Boolean {
    var backslashes = 0
    var i = line.length - 1
    while (i >= 0 && line[i] == '\\') {
        backslashes++
        i--
    }
    return backslashes % 2 == 1
}

// endregion
