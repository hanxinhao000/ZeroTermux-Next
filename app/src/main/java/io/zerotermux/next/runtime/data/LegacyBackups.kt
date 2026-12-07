package io.zerotermux.next.runtime.data

import java.time.LocalDateTime
import java.time.ZoneId
import io.zerotermux.next.runtime.LegacyBackupFile
import io.zerotermux.next.runtime.LegacyCompression

private const val BACKUP_DIR = "xinhao/data"

/**
 * Both places the original ZeroTermux kept backup packages: shared storage, or its own folder
 * under Android/data when that storage mode was chosen. [appExternalFiles] is the original app's
 * external files directory, not this app's.
 */
internal fun candidateDirectories(externalStorage: String, appExternalFiles: String): List<String> =
    listOf(externalStorage, appExternalFiles).map { "${it.trimEnd('/')}/$BACKUP_DIR" }.distinct()

private val BACKUP_TIME = Regex("""^(\d{4})_(\d{2})_(\d{2})_(\d{2})_(\d{2})_(\d{2})$""")

/**
 * Recognizes an original backup package by name. Renamed files still count; only the timestamp
 * is lost. Returns null when the name does not end in a backup suffix.
 */
internal fun recognize(path: String): LegacyBackupFile? {
    val name = path.substringAfterLast('/')
    val lowerName = name.lowercase()
    val (compression, suffix) = when {
        lowerName.endsWith(".tar.gz") -> LegacyCompression.Gzip to ".tar.gz"
        lowerName.endsWith(".tar.bz2") -> LegacyCompression.Bzip2 to ".tar.bz2"
        lowerName.endsWith(".tar.xz") -> LegacyCompression.Xz to ".tar.xz"
        lowerName.endsWith(".tar.z") -> LegacyCompression.Compress to ".tar.z"
        else -> return null
    }
    return LegacyBackupFile(path, compression, backupTime(name.dropLast(suffix.length)))
}

/** Parses the timestamp the original app wrote into the file name, in the device time zone. */
private fun backupTime(stem: String): Long? {
    val match = BACKUP_TIME.matchEntire(stem) ?: return null
    val (year, month, day, hour, minute, second) = match.destructured
    return runCatching {
        LocalDateTime.of(
            year.toInt(), month.toInt(), day.toInt(), hour.toInt(), minute.toInt(), second.toInt(),
        ).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    }.getOrNull()
}

/** Entries inside the package, under the archived data/data/com.termux/files tree. */
internal const val TERMUX_USR_ENTRY = "data/data/com.termux/files/usr"
internal const val TERMUX_HOME_ENTRY = "data/data/com.termux/files/home"

/** Import keeps only these two; the original restore moves usr and home out and discards the rest. */
internal val requiredEntries = listOf(TERMUX_USR_ENTRY, TERMUX_HOME_ENTRY)
