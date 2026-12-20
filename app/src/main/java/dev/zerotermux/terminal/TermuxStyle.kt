package dev.zerotermux.terminal

import dev.zerotermux.runtime.TermuxProperties

/**
 * Everything a Termux environment's files say about how its terminal looks and behaves, read
 * together so one reload gives screens a consistent picture: `termux.properties`,
 * `colors.properties` and `font.ttf`.
 *
 * [colors] is null when there is no colors file or it was rejected ([colorsError] names the
 * first bad key); [fontPath] is the host path of `~/.termux/font.ttf` when it exists and is not
 * empty, as official `checkForFontAndColors` requires.
 */
data class TermuxStyle(
    val properties: TermuxProperties = TermuxProperties(),
    val colors: TermuxColors? = null,
    val colorsError: String? = null,
    val fontPath: String? = null,
)
