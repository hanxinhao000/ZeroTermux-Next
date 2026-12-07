package io.zerotermux.next.runtime.data

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.Collections
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile

/**
 * The official Termux bootstrap archive: pinned download locations and checksums,
 * integrity verification, and extraction into the Termux prefix.
 *
 * The caller downloads the archive, runs [verify], checks the space with
 * [requiredSpace] and then calls [install]. Extraction goes to a staging directory
 * first and only becomes the prefix through an atomic rename once every entry is
 * written, so an interrupted or malformed install never leaves a half-written prefix.
 */
internal object TermuxBootstrap {

    /** Release tag of the pinned bootstrap archives on termux/termux-packages. */
    const val VERSION = "bootstrap-2026.12.06-r1+apt.android-7"

    /**
     * Second-stage script inside the prefix, relative to the prefix root. The runtime
     * runs it after installation so the package database finishes its setup.
     */
    const val SECOND_STAGE_SCRIPT =
        "etc/termux/termux-bootstrap/second-stage/termux-bootstrap-second-stage.sh"

    private const val SYMLINKS_ENTRY = "SYMLINKS.txt"
    private const val SYMLINK_SEPARATOR = '←'

    /**
     * Programs that must stay executable after extraction, mirroring termux-app's
     * TermuxInstaller. apt-helper is a single file in this archive rather than a
     * directory, so its prefix has no trailing slash.
     */
    private val EXECUTABLE_PREFIXES = listOf("bin/", "libexec/", "lib/apt/apt-helper", "lib/apt/methods/")
    private val EXECUTABLE_PERMISSIONS = PosixFilePermissions.fromString("rwx------")

    /** The bootstrap archives are published per termux-packages build architecture. */
    enum class Abi(val archiveName: String, val downloadUrl: String, val sha256: String) {
        AARCH64(
            archiveName = "aarch64",
            downloadUrl = "https://github.com/termux/termux-packages/releases/download/" +
                "bootstrap-2026.12.06-r1%2Bapt.android-7/bootstrap-aarch64.zip",
            sha256 = "ec8a753279a52b2499a60eaf9845aba34c1e079726ebd5eab0ce6287312b94ba",
        ),
        X86_64(
            archiveName = "x86_64",
            downloadUrl = "https://github.com/termux/termux-packages/releases/download/" +
                "bootstrap-2026.12.06-r1%2Bapt.android-7/bootstrap-x86_64.zip",
            sha256 = "4a4cb1ac0401148587add11d3eb38e94933c846dea750be9e9459f84b1986e21",
        ),
    }

    /** Outcome of [verify] and [install]; failures carry enough detail to report. */
    sealed interface Result {
        data object Success : Result

        /** The file's SHA-256 differs from the pinned value in [Abi.sha256]. */
        data class ChecksumMismatch(val expected: String, val actual: String) : Result

        /** The archive's uncompressed size exceeds the free space at the destination. */
        data class InsufficientSpace(val requiredBytes: Long, val availableBytes: Long) : Result

        /** A zip entry or a symlink would resolve outside the staging directory. */
        data class UnsafePath(val path: String) : Result

        /** Not a bootstrap archive: unreadable zip, or missing or malformed SYMLINKS.txt. */
        data class MalformedArchive(val reason: String) : Result

        /** Any other filesystem or archive I/O failure. */
        data class IoError(val message: String) : Result
    }

    /**
     * Compares the file's SHA-256 with the pinned checksum of [abi]. The caller runs
     * this after downloading and before [install]; installation does not re-check.
     */
    fun verify(file: File, abi: Abi): Result = try {
        val actual = sha256Hex(file)
        if (actual.equals(abi.sha256, ignoreCase = true)) {
            Result.Success
        } else {
            Result.ChecksumMismatch(expected = abi.sha256, actual = actual)
        }
    } catch (e: IOException) {
        Result.IoError(e.message ?: "cannot read ${file.path}")
    } catch (e: RuntimeException) {
        Result.IoError(e.message ?: "cannot read ${file.path}")
    }

    /**
     * Bytes needed to unpack [zip]: the sum of the uncompressed sizes of its entries.
     * Returns null when the file cannot be read as a zip.
     */
    fun requiredSpace(zip: File): Long? = try {
        ZipFile(zip).use { archive ->
            var total = 0L
            for (entry in Collections.list(archive.entries())) {
                total = addSaturated(total, entry.size)
            }
            total
        }
    } catch (e: IOException) {
        null
    } catch (e: RuntimeException) {
        null
    }

    /**
     * Extracts [zip] into [staging] and then atomically renames it to [prefix].
     *
     * [prefix] must not exist; a leftover [staging] is deleted first. Entry paths and
     * symlink locations are checked to stay inside [staging]. On any failure [staging]
     * is deleted again and the reason is returned instead of being thrown.
     */
    fun install(zip: File, prefix: File, staging: File): Result {
        val prefixPath = prefix.toPath().toAbsolutePath().normalize()
        val stagingPath = staging.toPath().toAbsolutePath().normalize()
        if (Files.exists(prefixPath)) {
            return Result.IoError("prefix already exists: ${prefix.path}")
        }
        try {
            if (Files.exists(stagingPath)) deleteTree(stagingPath)
            Files.createDirectories(stagingPath)
        } catch (e: IOException) {
            return Result.IoError(e.message ?: "cannot prepare ${staging.path}")
        }
        val result = try {
            installEntries(zip, stagingPath)
            Files.move(stagingPath, prefixPath, StandardCopyOption.ATOMIC_MOVE)
            Result.Success
        } catch (e: UnsafeEntryException) {
            Result.UnsafePath(e.entry)
        } catch (e: MalformedArchiveException) {
            Result.MalformedArchive(e.reason)
        } catch (e: NotEnoughSpaceException) {
            Result.InsufficientSpace(e.requiredBytes, e.availableBytes)
        } catch (e: ZipException) {
            Result.MalformedArchive(e.message ?: "not a readable zip archive")
        } catch (e: IOException) {
            Result.IoError(e.message ?: "cannot install ${zip.path}")
        } catch (e: RuntimeException) {
            Result.IoError(e.message ?: e.javaClass.simpleName)
        }
        if (result !is Result.Success) {
            runCatching { deleteTree(stagingPath) }
        }
        return result
    }

    /** Lowercase hex SHA-256 of [file]; throws [IOException] when it cannot be read. */
    internal fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun installEntries(zip: File, staging: Path) {
        ZipFile(zip).use { archive ->
            val entries = Collections.list(archive.entries())

            // Validate everything before writing a single file: entry paths must stay
            // inside staging, SYMLINKS.txt drives the links created at the end, and the
            // space check needs the uncompressed size of the whole archive.
            val symlinks = mutableListOf<Pair<String, String>>()
            var sawSymlinks = false
            var required = 0L
            for (entry in entries) {
                if (!isSafeChild(staging, entry.name)) throw UnsafeEntryException(entry.name)
                required = addSaturated(required, entry.size)
                if (entry.name == SYMLINKS_ENTRY) {
                    sawSymlinks = true
                    symlinks += readSymlinks(archive, entry, staging)
                }
            }
            if (!sawSymlinks) throw MalformedArchiveException("$SYMLINKS_ENTRY is missing")
            val available = Files.getFileStore(staging).usableSpace
            if (required > available) throw NotEnoughSpaceException(required, available)

            for (entry in entries) {
                if (entry.name == SYMLINKS_ENTRY) continue
                val target = staging.resolve(entry.name).normalize()
                if (entry.isDirectory) {
                    Files.createDirectories(target)
                } else {
                    Files.createDirectories(target.parent)
                    archive.getInputStream(entry).use { input -> Files.copy(input, target) }
                    if (EXECUTABLE_PREFIXES.any { entry.name.startsWith(it) }) {
                        Files.setPosixFilePermissions(target, EXECUTABLE_PERMISSIONS)
                    }
                }
            }
            createSymlinks(staging, symlinks)
        }
    }

    /**
     * SYMLINKS.txt lines are `target←link path`. Only the link location is written
     * into the prefix; the target is stored verbatim as the link content and may be
     * absolute or contain `..` on purpose, so it is not path-checked here.
     */
    private fun readSymlinks(archive: ZipFile, entry: ZipEntry, staging: Path): List<Pair<String, String>> {
        val links = mutableListOf<Pair<String, String>>()
        archive.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { reader ->
            for (line in reader.readLines()) {
                if (line.isBlank()) continue
                val parts = line.split(SYMLINK_SEPARATOR)
                if (parts.size != 2 || parts[0].isEmpty() || parts[1].isEmpty()) {
                    throw MalformedArchiveException("malformed line in $SYMLINKS_ENTRY")
                }
                if (!isSafeChild(staging, parts[1])) throw UnsafeEntryException(parts[1])
                links += parts[0] to parts[1]
            }
        }
        return links
    }

    /**
     * Links are created after all files so their parent directories exist. A link may
     * not sit under another link: its parents would then resolve through that link and
     * could escape the staging directory.
     */
    private fun createSymlinks(staging: Path, symlinks: List<Pair<String, String>>) {
        val created = mutableSetOf<Path>()
        for ((target, linkPath) in symlinks) {
            val link = staging.resolve(linkPath).normalize()
            var ancestor = link.parent
            while (ancestor != null && ancestor.startsWith(staging)) {
                if (ancestor in created) throw UnsafeEntryException(linkPath)
                ancestor = ancestor.parent
            }
            Files.createDirectories(link.parent)
            Files.createSymbolicLink(link, Paths.get(target))
            created.add(link)
        }
    }

    /** Lexical containment check: the resolved path must stay under the staging directory. */
    private fun isSafeChild(staging: Path, name: String): Boolean {
        if (name.isEmpty()) return false
        return try {
            staging.resolve(name).normalize().startsWith(staging)
        } catch (e: InvalidPathException) {
            false
        }
    }

    private fun deleteTree(root: Path) {
        // NOFOLLOW: a symlink to a directory must be removed as a link, never walked into.
        if (Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            Files.newDirectoryStream(root).use { children ->
                for (child in children) deleteTree(child)
            }
        }
        Files.deleteIfExists(root)
    }

    private fun addSaturated(total: Long, size: Long): Long = when {
        size < 0 -> total
        size > Long.MAX_VALUE - total -> Long.MAX_VALUE
        else -> total + size
    }

    private class UnsafeEntryException(val entry: String) : Exception(entry)
    private class MalformedArchiveException(val reason: String) : Exception(reason)
    private class NotEnoughSpaceException(val requiredBytes: Long, val availableBytes: Long) :
        Exception("need $requiredBytes bytes, have $availableBytes")
}
