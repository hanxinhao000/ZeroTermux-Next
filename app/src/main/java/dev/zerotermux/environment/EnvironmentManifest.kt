package dev.zerotermux.environment

import dev.zerotermux.common.plainText

/** The MIME the backup picker offers; xz content inside a tar keeps a generic type honest. */
internal const val BACKUP_MIME = "application/x-tar"

/** The backup package's suggested file name: <env>.ztbackup.tar.xz. */
internal fun backupFilename(name: String): String =
    name.plainText().map { if (it.isLetterOrDigit() || it in " -_.") it else '_' }
        .joinToString("").trim().take(72).trim('.').ifBlank { "backup" } + ".ztbackup.tar.xz"
