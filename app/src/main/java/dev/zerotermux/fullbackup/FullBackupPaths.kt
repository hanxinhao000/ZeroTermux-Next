package dev.zerotermux.fullbackup

/**
 * Entry names are relative paths under the restore directory. A name that is absolute, empty,
 * or has `.`/`..` segments could land outside it, so the writer refuses to write one and the
 * restorer refuses to create one.
 */
internal object FullBackupPaths {
    fun segments(path: String): List<String> {
        if (path.isEmpty() || path.startsWith("/") || path.contains('\u0000') || path.endsWith("/")) {
            throw FullBackupException(FullBackupFailure.UnsafeEntry, "an entry name is not a relative path")
        }
        val parts = path.split('/')
        for (part in parts) {
            if (part.isEmpty() || part == "." || part == "..") {
                throw FullBackupException(FullBackupFailure.UnsafeEntry, "an entry name leaves its directory")
            }
        }
        return parts
    }

    fun requireSafe(path: String) {
        segments(path)
    }
}
