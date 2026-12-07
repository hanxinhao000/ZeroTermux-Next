package io.zerotermux.next.runtime.data

import java.time.LocalDateTime
import java.time.ZoneId
import io.zerotermux.next.runtime.ElfArchitecture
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

// e_machine sits at byte 18 of the ELF header in both 32- and 64-bit objects.
private const val ELF_HEADER_MIN_SIZE = 20
private const val EM_386 = 3
private const val EM_ARM = 40
private const val EM_X86_64 = 62
private const val EM_AARCH64 = 183

/**
 * Architecture of the binaries a package carries, read from the ELF header's e_machine. Anything
 * that is not a recognizable ELF header reports Unknown instead of guessing, so the caller can
 * refuse the import (decision 0017).
 */
internal fun elfArchitecture(header: ByteArray): ElfArchitecture {
    if (header.size < ELF_HEADER_MIN_SIZE) return ElfArchitecture.Unknown
    val isElf = header[0] == 0x7F.toByte() && header[1] == 'E'.code.toByte() &&
        header[2] == 'L'.code.toByte() && header[3] == 'F'.code.toByte()
    val elfClass = header[4].toInt() and 0xFF
    val byteOrder = header[5].toInt() and 0xFF
    // EI_CLASS 1/2 and EI_DATA 1/2 are the only values ELF defines.
    if (!isElf || elfClass !in 1..2 || byteOrder !in 1..2) return ElfArchitecture.Unknown
    val first = header[18].toInt() and 0xFF
    val second = header[19].toInt() and 0xFF
    val machine = if (byteOrder == 1) first or (second shl 8) else (first shl 8) or second
    return when (machine) {
        EM_386 -> ElfArchitecture.X86
        EM_ARM -> ElfArchitecture.Arm
        EM_X86_64 -> ElfArchitecture.X86_64
        EM_AARCH64 -> ElfArchitecture.Arm64
        else -> ElfArchitecture.Unknown
    }
}

/** Entries an export writes, identical to the original layout so ZeroTermux can restore it too. */
internal val exportLayout = listOf(TERMUX_USR_ENTRY, TERMUX_HOME_ENTRY)

internal const val MANIFEST_FILE_NAME = "zerotermux-next.json"
private const val MANIFEST_FORMAT = "zerotermux-backup"

/**
 * Manifest placed at the package root for this app to read on import; the original ZeroTermux
 * ignores unknown files during restore. [runtime] is the engine name (for example "proot"), kept
 * as a plain string so this layer does not depend on the launch-spec types.
 */
internal fun exportManifest(name: String, runtime: String, createdAt: Long): String =
    "{\"format\":\"$MANIFEST_FORMAT\",\"name\":${jsonString(name)}," +
        "\"createdAt\":$createdAt,\"runtime\":${jsonString(runtime)}}"

/** JSONObject is part of Android and unavailable to unit tests, so strings are escaped by hand. */
private fun jsonString(value: String): String = buildString(value.length + 2) {
    append('"')
    value.forEach { char ->
        when (char) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\b' -> append("\\b")
            '\u000C' -> append("\\f")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (char < ' ') {
                append("\\u").append(char.code.toString(16).padStart(4, '0'))
            } else {
                append(char)
            }
        }
    }
    append('"')
}
