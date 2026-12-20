package dev.zerotermux.environment

import dev.zerotermux.common.plainText
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The MIME the backup picker offers. octet-stream keeps the provider from appending its own
 * extension — the name already carries .ztbackup.tar.zst, and the zstd payload would read
 * oddly as application/zstd anyway.
 */
internal const val BACKUP_MIME = "application/octet-stream"

/**
 * The backup package's suggested file name. A Termux environment is named the way the
 * original ZeroTermux names its package, <yyyy_MM_dd_HH_mm_ss>.tar.gz, because the original
 * restore lists only names ending in tar.gz, tar.bz2 or tar.xz; other environments are
 * <env>.ztbackup.tar.zst.
 */
internal fun backupFilename(
    name: String,
    runtime: RuntimeKind,
    nowMillis: Long = System.currentTimeMillis(),
): String {
    if (runtime == RuntimeKind.Termux) {
        return SimpleDateFormat("yyyy_MM_dd_HH_mm_ss", Locale.ROOT).format(Date(nowMillis)) + ".tar.gz"
    }
    return name.plainText().map { if (it.isLetterOrDigit() || it in " -_.") it else '_' }
        .joinToString("").trim().take(72).trim('.').ifBlank { "backup" } + ".ztbackup.tar.zst"
}
