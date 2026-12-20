package dev.zerotermux.terminal.data

import dev.zerotermux.environment.data.termuxHomeDir
import dev.zerotermux.environment.data.termuxPrefixDir
import dev.zerotermux.terminal.TERMUX_PROPERTIES_HOME
import dev.zerotermux.terminal.TermuxProperties
import dev.zerotermux.terminal.parseTermuxProperties
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Properties

/** The two places Termux reads, in priority order, relative to the Termux home (`TERMUX_PROPERTIES_FILE_PATHS_LIST`). */
internal val TERMUX_PROPERTIES_RELATIVE_PATHS = listOf(".termux/termux.properties", ".config/termux/termux.properties")

private const val PREFIX_GUEST = "/data/data/com.termux/files/usr"

/** [readTermuxProperties] for the Termux environment [id] under [filesDir]; what session start and reload call. */
fun readTermuxProperties(filesDir: File, id: Long): TermuxProperties =
    readTermuxProperties(termuxHomeDir(filesDir, id), termuxPrefixDir(filesDir, id))

/**
 * Reads the effective `termux.properties` of one Termux environment, every call from disk: the
 * file is the source of truth and a session start or `termux-reload-settings` must see the
 * latest content (doc/runtime.md, "Termux properties").
 *
 * The first candidate that is a regular file (links are not followed, like the official
 * `getPropertiesFileFromList`) and readable wins; a file that cannot be parsed reads as no file,
 * the official behaviour on `load` failure being an all-defaults result. [homeDir] and
 * [prefixDir] are the host directories bound at the Termux home and prefix; they let
 * `default-working-directory`, a guest path, be checked on the host.
 */
fun readTermuxProperties(homeDir: File, prefixDir: File): TermuxProperties {
    val usable = { guest: String -> guestDirectoryUsable(guest, homeDir, prefixDir) }
    for (relative in TERMUX_PROPERTIES_RELATIVE_PATHS) {
        val file = File(homeDir, relative)
        val path = file.toPath()
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || !file.canRead()) continue
        val properties = Properties()
        try {
            file.inputStream().use { properties.load(InputStreamReader(it, StandardCharsets.UTF_8)) }
        } catch (e: IOException) {
            return parseTermuxProperties(Properties(), usable)
        } catch (e: IllegalArgumentException) {
            // Properties.load rejects a malformed \u escape.
            return parseTermuxProperties(Properties(), usable)
        }
        return parseTermuxProperties(properties, usable, "$TERMUX_PROPERTIES_HOME/$relative")
    }
    return parseTermuxProperties(Properties(), usable)
}

/** Whether [guest] names an existing, readable directory, mapping the Termux home and prefix onto their host directories. */
internal fun guestDirectoryUsable(guest: String, homeDir: File, prefixDir: File): Boolean {
    val host = when {
        guest == TERMUX_PROPERTIES_HOME -> homeDir
        guest.startsWith("$TERMUX_PROPERTIES_HOME/") -> File(homeDir, guest.removePrefix("$TERMUX_PROPERTIES_HOME/"))
        guest == PREFIX_GUEST -> prefixDir
        guest.startsWith("$PREFIX_GUEST/") -> File(prefixDir, guest.removePrefix("$PREFIX_GUEST/"))
        else -> File(guest)
    }
    return host.isDirectory && host.canRead()
}
