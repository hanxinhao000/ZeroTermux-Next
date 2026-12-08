package dev.zerotermux.common

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * Deletes [root] and everything under it without ever following a symbolic link: a link to a
 * directory is removed as a link, so a tree can never delete files outside itself. Every entry
 * is attempted even when some fail; the result reports whether [root] itself is gone, so a
 * caller can keep the record of whatever survived and offer a retry.
 */
internal fun deleteTree(root: Path): Boolean {
    if (Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
        try {
            Files.newDirectoryStream(root).use { children ->
                for (child in children) deleteTree(child)
            }
        } catch (e: IOException) {
            // The listing failed; the delete below still runs and reports what remains.
        }
    }
    return try {
        Files.deleteIfExists(root)
        !Files.exists(root, LinkOption.NOFOLLOW_LINKS)
    } catch (e: IOException) {
        false
    }
}
