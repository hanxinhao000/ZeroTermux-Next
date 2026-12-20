package dev.zerotermux.environment.data

import dev.zerotermux.runtime.TermuxProperties
import dev.zerotermux.runtime.data.readTermuxProperties
import java.io.File

/** [readTermuxProperties] for the Termux environment [id] under [filesDir]; what session start and reload call. */
internal fun readTermuxProperties(filesDir: File, id: Long): TermuxProperties =
    readTermuxProperties(termuxHomeDir(filesDir, id), termuxPrefixDir(filesDir, id))
