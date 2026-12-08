package dev.zerotermux.plugins.data

import java.io.File
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest

/**
 * Integrity of an installed plugin's files. At install time the version directory is
 * sealed without write permission bits and a hash of its content is recorded; every
 * later scan recomputes the hash and a mismatch marks the plugin tampered, which
 * keeps it disabled until it is reinstalled.
 *
 * The bits and the hash cover what the runtime cannot: chroot-ng binds the directory
 * read-only outright, PRoot has no read-only bind and its fake root can pass the
 * permission checks anyway, so there the hash is what catches a change, and the
 * Termux environment isolates nothing at all — a script that restores the write
 * bit can still change the files, but the change is caught at the next scan.
 */
internal object PluginIntegrity {

    private val WRITE_BITS = setOf(
        PosixFilePermission.OWNER_WRITE,
        PosixFilePermission.GROUP_WRITE,
        PosixFilePermission.OTHERS_WRITE,
    )

    /**
     * Removes every write permission bit under [root], directories included, so guest
     * processes can read and execute but cannot create, modify or delete entries.
     * Throws when a permission change fails; the caller treats the install as failed
     * rather than leave unrecorded writable files behind.
     */
    fun seal(root: File) {
        Files.walk(root.toPath()).use { paths ->
            paths.forEach { path -> sealPath(path) }
        }
    }

    private fun sealPath(path: Path) {
        if (POSIX_SUPPORTED) {
            Files.setPosixFilePermissions(path, Files.getPosixFilePermissions(path) - WRITE_BITS)
        } else {
            path.toFile().setWritable(false)
        }
    }

    /**
     * SHA-256 over every regular file under [root]: each file contributes its path
     * relative to [root] and its own SHA-256, so edits, additions, removals and renames
     * all change the result. Returns null when the tree cannot be read completely or
     * holds anything that is not a regular file or directory — an unverifiable tree
     * must never pass as intact.
     */
    fun contentHash(root: File): String? {
        val rootPath = root.toPath()
        val paths = mutableListOf<Path>()
        try {
            Files.walk(rootPath).use { stream -> stream.forEach { paths.add(it) } }
        } catch (e: IOException) {
            return null
        } catch (e: UncheckedIOException) {
            return null
        } catch (e: RuntimeException) {
            return null
        }
        val files = mutableListOf<Path>()
        for (path in paths) {
            if (path == rootPath) continue
            when {
                Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) -> Unit
                Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) -> files.add(path)
                else -> return null
            }
        }
        files.sort()
        val digest = MessageDigest.getInstance("SHA-256")
        for (file in files) {
            val name = rootPath.relativize(file).toString().replace(File.separatorChar, '/')
            val hash = try {
                PluginPackages.sha256(file.toFile())
            } catch (e: IOException) {
                return null
            } catch (e: RuntimeException) {
                return null
            }
            digest.update("$name:$hash\n".toByteArray(Charsets.UTF_8))
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private val POSIX_SUPPORTED =
        FileSystems.getDefault().supportedFileAttributeViews().contains("posix")
}
