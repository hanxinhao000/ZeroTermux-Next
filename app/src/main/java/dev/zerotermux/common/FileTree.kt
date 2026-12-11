package dev.zerotermux.common

import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission

/**
 * Immediate children of [dir] as [Path]s; empty when the directory cannot be listed.
 * java.io.File#list* hands each dirent name to JNI NewStringUTF, which aborts the whole
 * process on names that are not valid modified UTF-8 — names a Linux guest creates
 * freely. nio directory streams keep the raw bytes, so such trees stay listable; an
 * entry's name only becomes a String (with replacement characters) if a caller asks.
 */
internal fun listDirEntries(dir: Path): List<Path> =
    runCatching {
        Files.newDirectoryStream(dir).use { stream -> stream.toList() }
    }.getOrDefault(emptyList())

/**
 * Deletes [root] and everything under it without ever following a symbolic link: a link to a
 * directory is removed as a link, so a tree can never delete files outside itself. Every entry
 * is attempted even when some fail; the result reports whether [root] itself is gone, so a
 * caller can keep the record of whatever survived and offer a retry.
 */
internal fun deleteTree(root: Path): Boolean {
    if (Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
        makeOwnerWritable(root)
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

/**
 * Adds owner read, write and execute to [dir] when the permission bits lack them, so trees
 * stored without them (a distro's read-only root directory, sealed plugin packages, unpacked
 * rootfs) stay listable, traversable and removable. The change only succeeds for the owner,
 * so entries the process does not own keep their bits and the delete reports the failure
 * honestly instead of skipping it.
 */
private fun makeOwnerWritable(dir: Path) {
    runCatching {
        if (POSIX_SUPPORTED) {
            Files.setPosixFilePermissions(
                dir,
                Files.getPosixFilePermissions(dir) + OWNER_DIR_BITS,
            )
        } else {
            dir.toFile().setWritable(true)
            dir.toFile().setReadable(true)
            dir.toFile().setExecutable(true)
        }
    }
}

private val OWNER_DIR_BITS = setOf(
    PosixFilePermission.OWNER_READ,
    PosixFilePermission.OWNER_WRITE,
    PosixFilePermission.OWNER_EXECUTE,
)

private val POSIX_SUPPORTED =
    FileSystems.getDefault().supportedFileAttributeViews().contains("posix")
