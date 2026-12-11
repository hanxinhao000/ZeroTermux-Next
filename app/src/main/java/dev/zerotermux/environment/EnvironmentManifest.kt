package dev.zerotermux.environment

import dev.zerotermux.common.plainText

/**
 * The MIME the backup picker offers. octet-stream keeps the provider from appending its own
 * extension — the name already carries .ztbackup.tar.zst, and the zstd payload would read
 * oddly as application/zstd anyway.
 */
internal const val BACKUP_MIME = "application/octet-stream"

/** The backup package's suggested file name: <env>.ztbackup.tar.zst. */
internal fun backupFilename(name: String): String =
    name.plainText().map { if (it.isLetterOrDigit() || it in " -_.") it else '_' }
        .joinToString("").trim().take(72).trim('.').ifBlank { "backup" } + ".ztbackup.tar.zst"
