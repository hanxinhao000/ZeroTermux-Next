package dev.zerotermux.environment

import dev.zerotermux.common.plainText

/**
 * The MIME the backup picker offers. octet-stream keeps the provider from appending its own
 * extension — the name already carries .ztbackup.tar.xz, and the xz payload would read oddly
 * as application/x-tar anyway.
 */
internal const val BACKUP_MIME = "application/octet-stream"

/** The backup package's suggested file name: <env>.ztbackup.tar.xz. */
internal fun backupFilename(name: String): String =
    name.plainText().map { if (it.isLetterOrDigit() || it in " -_.") it else '_' }
        .joinToString("").trim().take(72).trim('.').ifBlank { "backup" } + ".ztbackup.tar.xz"
