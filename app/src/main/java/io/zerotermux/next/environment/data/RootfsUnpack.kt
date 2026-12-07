package io.zerotermux.next.environment.data

import io.zerotermux.next.environment.RootfsSource
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermission
import java.util.zip.GZIPInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.tukaani.xz.XZInputStream

/**
 * Unpacks a catalog rootfs archive into a staging directory, following the plugin package's
 * safety rules — every written path must stay inside the root — with the one documented
 * difference that symbolic links are allowed as long as their targets also stay inside the
 * root (doc/runtime.md; merged-/usr distributions cannot work without them). The archive's
 * declared [RootfsSource.format] decides which subtree of the tar is the rootfs; anything else
 * in the archive is ignored.
 */
internal object RootfsUnpack {

    sealed interface Result {
        /** [files] regular files were written. */
        data class Success(val files: Int) : Result

        /** The format or compression is one this build does not unpack. */
        data object Unsupported : Result

        /** An entry would land outside the root, or the archive is malformed. */
        data object Unsafe : Result

        /** The filesystem reported it is out of space. */
        data object NoSpace : Result

        data class Failed(val message: String) : Result
    }

    private class UnsafeArchive : Exception()

    /** Streams the archive's [compression] into a tar reader; null means unsupported. */
    private fun tarStream(archive: File, compression: String): TarArchiveInputStream? {
        val raw = FileInputStream(archive).buffered()
        val inflated = try {
            when (compression) {
                "none" -> raw
                "gz", "gzip" -> GZIPInputStream(raw)
                "xz" -> XZInputStream(raw)
                else -> {
                    raw.close()
                    return null
                }
            }
        } catch (e: IOException) {
            raw.close()
            throw e
        }
        return TarArchiveInputStream(BufferedInputStream(inflated), Charsets.UTF_8.name())
    }

    /**
     * Extracts the rootfs part of [archive] into [staging], which must not exist yet or be
     * empty; [onBytes] receives the running count of uncompressed file bytes written.
     */
    fun unpack(
        archive: File,
        staging: File,
        source: RootfsSource,
        onBytes: (Long) -> Unit = {},
    ): Result {
        val tar = try {
            tarStream(archive, source.compression)
        } catch (e: IOException) {
            return if (e.isNoSpace()) Result.NoSpace else Result.Failed(e.message ?: "io")
        } ?: return Result.Unsupported
        return try {
            extract(tar, staging.toPath().toAbsolutePath().normalize(), source, onBytes)
        } catch (e: UnsafeArchive) {
            Result.Unsafe
        } catch (e: IOException) {
            if (e.isNoSpace()) Result.NoSpace else Result.Failed(e.message ?: "io")
        } finally {
            runCatching { tar.close() }
        }
    }

    private fun extract(
        tar: TarArchiveInputStream,
        root: Path,
        source: RootfsSource,
        onBytes: (Long) -> Unit,
    ): Result {
        Files.createDirectories(root)
        var files = 0
        var written = 0L
        // Backup archives hide the distro under home/<name>/; the prefix is only known once an
        // entry reveals it, so members are matched lazily and everything before it is skipped.
        var backupPrefix: String? = null
        val fixedPrefix = when (source.format) {
            "rootfs-tar" -> ""
            "zerotermux-rootfs" -> "rootfs/"
            else -> null // zerotermux-backup resolves its prefix while scanning
        }
        val hardlinks = mutableListOf<Pair<Path, String>>()
        val dirModes = mutableListOf<Pair<Path, Int>>()
        var entry = tar.nextEntry
        while (entry != null) {
            val name = normalizeEntryName(entry.name)
            val rel = when {
                fixedPrefix != null -> underPrefix(name, fixedPrefix)
                else -> {
                    val detected = backupPrefix ?: detectBackupPrefix(name)
                    if (detected != null) backupPrefix = detected
                    backupPrefix?.let { underPrefix(name, it) }
                }
            }
            if (rel != null && rel.isNotEmpty()) {
                val target = safeChild(root, rel)
                when {
                    entry.isDirectory -> {
                        Files.createDirectories(target)
                        entry.mode?.let { dirModes += target to it }
                    }
                    entry.isSymbolicLink -> writeLink(root, target, entry.linkName)
                    entry.isLink -> hardlinks += target to (entry.linkName ?: "")
                    else -> {
                        Files.createDirectories(target.parent)
                        written += writeFile(tar, target, entry.size)
                        entry.mode?.let { applyMode(target, it) }
                        files++
                        onBytes(written)
                    }
                }
            }
            entry = tar.nextEntry
        }
        if (fixedPrefix == null && backupPrefix == null) return Result.Unsupported
        // Hard links resolve after every regular file exists; their linkName is an archive
        // member path, so it goes through the same prefix mapping as entry names.
        for ((link, archiveTarget) in hardlinks) {
            val targetRel = mapArchiveName(archiveTarget, fixedPrefix, backupPrefix)
                ?: throw UnsafeArchive()
            val target = safeChild(root, targetRel)
            if (!Files.exists(target)) throw UnsafeArchive()
            Files.createDirectories(link.parent)
            Files.deleteIfExists(link)
            Files.createLink(link, target)
        }
        for ((dir, mode) in dirModes) applyMode(dir, mode)
        return Result.Success(files)
    }

    /** [name] with [prefix] removed, or null when the member sits outside that subtree. */
    private fun underPrefix(name: String, prefix: String): String? =
        name.takeIf { it.startsWith(prefix) }?.removePrefix(prefix)

    /** The archive member name a hard link points at, mapped into rootfs-relative form. */
    private fun mapArchiveName(raw: String, fixedPrefix: String?, backupPrefix: String?): String? {
        val name = normalizeEntryName(raw)
        return when {
            fixedPrefix != null -> underPrefix(name, fixedPrefix)
            else -> backupPrefix?.let { underPrefix(name, it) }
        }?.ifEmpty { null }
    }

    /**
     * `data/data/com.termux/files/home/<name>/` is where a legacy backup keeps the embedded
     * distro; the first member under it fixes the prefix for the whole archive.
     */
    private fun detectBackupPrefix(name: String): String? {
        val marker = "data/data/com.termux/files/home/"
        if (!name.startsWith(marker)) return null
        val rest = name.removePrefix(marker)
        val slash = rest.indexOf('/')
        if (slash <= 0) return null
        return marker + rest.substring(0, slash) + "/"
    }

    /**
     * The member name with a leading "./" run removed and the trailing slash of directory
     * entries trimmed. Absolute paths and backslashes are refused outright: they either escape
     * the root or hide one behind a separator the host does not treat as one.
     */
    private fun normalizeEntryName(raw: String): String {
        var name = raw
        while (name.startsWith("./")) name = name.substring(2)
        // "./" and "." name the archive root itself; callers skip the empty result like any
        // member outside the declared subtree.
        if (name.isEmpty() || name == ".") return ""
        if (name.startsWith("/") || name.contains('\\')) throw UnsafeArchive()
        return name.trimEnd('/')
    }

    /**
     * The file [rel] names inside [root]; "." , ".." and empty segments are refused, matching
     * the plugin package rules, and the resolved path must stay under [root].
     *
     * No directory on the way may be a symlink the archive created earlier: the checks here
     * and in [writeLink] work on the path text, which only matches the disk while every parent
     * is a real directory. Through a link such as "d -> ." a later "d/l -> ../x" would pass the
     * text check yet point outside [root]. Real rootfs archives never place members under a
     * symlinked directory, and an existing symlink at the target itself is replaced, not
     * followed.
     */
    private fun safeChild(root: Path, rel: String): Path {
        val segments = rel.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) throw UnsafeArchive()
        val resolved = root.resolve(rel).normalize()
        if (!resolved.startsWith(root)) throw UnsafeArchive()
        var parent = resolved.parent
        while (parent != root) {
            if (Files.isSymbolicLink(parent)) throw UnsafeArchive()
            parent = parent.parent
        }
        return resolved
    }

    /**
     * A symlink is stored as a path relative to its own directory — absolute guest targets like
     * "/usr/lib" become the equivalent "../usr/lib" — so the link can never point outside [root]
     * on the host while resolving identically inside the guest.
     */
    private fun writeLink(root: Path, link: Path, rawTarget: String?) {
        val target = rawTarget?.takeIf { it.isNotBlank() } ?: throw UnsafeArchive()
        val resolved = if (target.startsWith("/")) {
            root.resolve(target.removePrefix("/")).normalize()
        } else {
            link.parent.resolve(target).normalize()
        }
        if (!resolved.startsWith(root)) throw UnsafeArchive()
        val stored = link.parent.relativize(resolved).toString().replace('\\', '/')
            .ifEmpty { "." }
        runCatching { Files.deleteIfExists(link) }
        try {
            Files.createSymbolicLink(link, Paths.get(stored))
        } catch (e: IOException) {
            throw UnsafeArchive()
        }
    }

    private fun writeFile(tar: TarArchiveInputStream, target: Path, size: Long): Long {
        if (Files.isSymbolicLink(target)) Files.delete(target)
        var written = 0L
        FileOutputStream(target.toFile()).use { out ->
            val buffer = ByteArray(64 * 1024)
            while (written < size) {
                val read = tar.read(buffer, 0, minOf(buffer.size.toLong(), size - written).toInt())
                if (read < 0) throw UnsafeArchive()
                out.write(buffer, 0, read)
                written += read
            }
        }
        return written
    }

    /** Owner, group and other rwx bits from the tar mode; setuid bits cannot be expressed. */
    private fun applyMode(path: Path, mode: Int) {
        val perms = mutableSetOf<PosixFilePermission>()
        fun add(flag: Int, vararg p: PosixFilePermission) {
            if (mode and flag != 0) perms += p
        }
        add(0b100_000_000, PosixFilePermission.OWNER_READ)
        add(0b010_000_000, PosixFilePermission.OWNER_WRITE)
        add(0b001_000_000, PosixFilePermission.OWNER_EXECUTE)
        add(0b000_100_000, PosixFilePermission.GROUP_READ)
        add(0b000_010_000, PosixFilePermission.GROUP_WRITE)
        add(0b000_001_000, PosixFilePermission.GROUP_EXECUTE)
        add(0b000_000_100, PosixFilePermission.OTHERS_READ)
        add(0b000_000_010, PosixFilePermission.OTHERS_WRITE)
        add(0b000_000_001, PosixFilePermission.OTHERS_EXECUTE)
        if (perms.isNotEmpty()) Files.setPosixFilePermissions(path, perms)
    }

    private fun IOException.isNoSpace(): Boolean =
        message?.contains("ENOSPC") == true || message?.contains("No space", ignoreCase = true) == true
}
