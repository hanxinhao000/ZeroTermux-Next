package io.zerotermux.next.plugins.data

import io.zerotermux.next.plugins.PluginManifest
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Collections
import java.util.zip.ZipException
import java.util.zip.ZipFile

/**
 * `.ztplugin` packages: a zip archive with `plugin.json` at its root (decision 0020). Plugins
 * carry no Android code, so installing one means checking the archive, unpacking it under the
 * plugins root and tracking which version is current; running its scripts is the launcher's job.
 *
 * Versions live at `<pluginsRoot>/<id>/<version>` with `<id>/current` and `<id>/previous` as
 * plain text files naming versions, never symlinks. A fresh install keeps the previous version
 * on disk until [commit] confirms the new one works, and [rollback] points `current` back.
 */
internal object PluginPackages {

    private const val MANIFEST_ENTRY = "plugin.json"
    private const val CURRENT_FILE = "current"
    private const val PREVIOUS_FILE = "previous"
    private const val STAGING_SUFFIX = ".staging"

    // Entry and size caps guard against decompression bombs; sizes count the bytes actually
    // read from the archive, not the sizes recorded in the zip headers.
    private const val MAX_ENTRIES = 2000
    private const val MAX_TOTAL_BYTES = 50L * 1024 * 1024
    private const val MAX_FILE_BYTES = 20L * 1024 * 1024

    // External file attributes hold the Unix mode in their high two bytes on archives written
    // on Unix; S_IFMT masks the file type and S_IFLNK marks a symbolic link.
    private const val S_IFMT = 0xF000
    private const val S_IFLNK = 0xA000
    private const val EOCD_SIGNATURE = 0x06054b50L
    private const val CENTRAL_DIRECTORY_SIGNATURE = 0x02014b50L
    private const val MAX_CENTRAL_DIRECTORY_BYTES = 64L * 1024 * 1024

    private val SAFE_COMPONENT = Regex("[A-Za-z0-9._+-]+")

    /** Outcome of [inspect] and [install]; a failure names the check that rejected the package. */
    sealed interface PackageResult {
        /** The package passed every check; [manifest] is what plugin.json declared. */
        data class Success(val manifest: PluginManifest) : PackageResult

        /** The file is not a readable zip archive. */
        data object NotAZip : PackageResult

        /** `plugin.json` is missing at the package root. */
        data object MissingManifest : PackageResult

        /** `plugin.json` did not parse, or the manifest cannot name install directories. */
        data object InvalidManifest : PackageResult

        /** An entry path is absolute, contains `..` or a backslash, or has empty or dot segments. */
        data class UnsafePath(val entry: String) : PackageResult

        /** The entry is a symbolic link (S_IFLNK in the zip external attributes). */
        data class SymbolicLink(val entry: String) : PackageResult

        /** The archive holds more entries than the limit. */
        data class TooManyEntries(val count: Int) : PackageResult

        /** One file decompresses to more bytes than the per-file limit. */
        data class FileTooLarge(val entry: String, val size: Long) : PackageResult

        /** All files together decompress to more bytes than the total limit. */
        data class PackageTooLarge(val size: Long) : PackageResult

        /** The manifest references a file the package does not contain. */
        data class MissingFile(val path: String) : PackageResult

        /** Any other filesystem or archive I/O failure. */
        data class IoError(val message: String) : PackageResult
    }

    /**
     * Checks [zip] without extracting it. Every entry path must stay inside the package root,
     * links are refused, the entry count and the decompressed sizes stay under the caps, and
     * every file the manifest references must be in the archive. [parse] turns the plugin.json
     * text into a manifest, returning null when it is invalid; manifest validation itself
     * belongs to the parser.
     */
    fun inspect(zip: File, parse: (String) -> PluginManifest?): PackageResult {
        val archive = try {
            ZipFile(zip)
        } catch (e: ZipException) {
            return PackageResult.NotAZip
        } catch (e: IOException) {
            return PackageResult.IoError(e.message ?: "cannot read ${zip.path}")
        } catch (e: RuntimeException) {
            return PackageResult.IoError(e.message ?: "cannot read ${zip.path}")
        }
        return try {
            archive.use { inspectEntries(it, zip, parse) }
        } catch (e: ZipException) {
            PackageResult.NotAZip
        } catch (e: IOException) {
            PackageResult.IoError(e.message ?: "cannot read ${zip.path}")
        } catch (e: RuntimeException) {
            PackageResult.IoError(e.message ?: "cannot inspect ${zip.path}")
        }
    }

    /**
     * Installs a package that [inspect] accepts as `<pluginsRoot>/<id>/<version>`: entries are
     * unpacked into `<version>.staging` first and the directory is renamed into place only when
     * every file is written, so an interrupted install leaves no half-installed version.
     * `current` then names the new version while `previous` keeps the one it replaced; the old
     * version directory stays until [commit] or [rollback] resolves the update.
     */
    fun install(zip: File, pluginsRoot: File, parse: (String) -> PluginManifest?): PackageResult {
        val inspected = inspect(zip, parse)
        if (inspected !is PackageResult.Success) return inspected
        val manifest = inspected.manifest

        val pluginDir = File(pluginsRoot, manifest.id)
        val stagingPath = pluginDir.toPath().resolve("${manifest.version}$STAGING_SUFFIX")
        val targetPath = pluginDir.toPath().resolve(manifest.version)
        try {
            if (Files.exists(stagingPath)) deleteTree(stagingPath)
            Files.createDirectories(stagingPath)
        } catch (e: IOException) {
            return PackageResult.IoError(e.message ?: "cannot prepare ${stagingPath}")
        } catch (e: RuntimeException) {
            return PackageResult.IoError(e.message ?: "cannot prepare ${stagingPath}")
        }

        val result = try {
            extractEntries(zip, stagingPath)
            if (Files.exists(targetPath)) deleteTree(targetPath)
            moveIntoPlace(stagingPath, targetPath)
            updatePointers(pluginDir, manifest.version)
            PackageResult.Success(manifest)
        } catch (e: UnsafeEntryException) {
            PackageResult.UnsafePath(e.entry)
        } catch (e: ZipException) {
            PackageResult.NotAZip
        } catch (e: IOException) {
            PackageResult.IoError(e.message ?: "cannot install ${zip.path}")
        } catch (e: RuntimeException) {
            PackageResult.IoError(e.message ?: e.javaClass.simpleName)
        }
        if (result !is PackageResult.Success) {
            runCatching { deleteTree(stagingPath) }
            // A plugin directory left empty by the failed install is removed again.
            if (pluginDir.isDirectory && pluginDir.listFiles()?.isEmpty() == true) {
                runCatching { pluginDir.delete() }
            }
        }
        return result
    }

    /**
     * Confirms the version [current] names for plugin [id]: every other version directory and
     * the rollback pointer are removed. Returns false when the plugin or its pointer is missing
     * or the cleanup fails.
     */
    fun commit(pluginsRoot: File, id: String): Boolean {
        val dir = pluginDirOrNull(pluginsRoot, id) ?: return false
        return try {
            val current = File(dir, CURRENT_FILE)
            if (!current.isFile) return false
            val keep = current.readText().trim()
            if (!File(dir, keep).isDirectory) return false
            dir.listFiles()?.forEach { child ->
                if (child.isDirectory && child.name != keep) deleteTree(child.toPath())
            }
            File(dir, PREVIOUS_FILE).delete()
            true
        } catch (e: IOException) {
            false
        }
    }

    /**
     * Points `current` of plugin [id] back at the version `previous` names, keeping the failed
     * version on disk until [commit]. Returns false when there is no rollback target or it does
     * not name an installed version.
     */
    fun rollback(pluginsRoot: File, id: String): Boolean {
        val dir = pluginDirOrNull(pluginsRoot, id) ?: return false
        return try {
            val previous = File(dir, PREVIOUS_FILE)
            if (!previous.isFile) return false
            val target = previous.readText().trim()
            if (!isSafeComponent(target) || !File(dir, target).isDirectory) return false
            File(dir, CURRENT_FILE).writeText(target)
            previous.delete()
            true
        } catch (e: IOException) {
            false
        }
    }

    /** Removes every installed version of [id] and its writable data directory. */
    fun uninstall(pluginsRoot: File, id: String, dataRoot: File) {
        if (!isSafeComponent(id)) return
        // Each removal is independent; a partial failure is retried by the next uninstall.
        runCatching { deleteTree(File(pluginsRoot, id).toPath()) }
        runCatching { deleteTree(File(dataRoot, id).toPath()) }
    }

    /** Lowercase hex SHA-256 of [file]; throws [IOException] when it cannot be read. */
    fun sha256(file: File): String {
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

    private fun inspectEntries(
        archive: ZipFile,
        zip: File,
        parse: (String) -> PluginManifest?,
    ): PackageResult {
        val entries = Collections.list(archive.entries())
        if (entries.size > MAX_ENTRIES) return PackageResult.TooManyEntries(entries.size)

        val links = symlinkEntryNames(zip)
        val fileNames = HashSet<String>(entries.size)
        var manifestBytes: ByteArrayOutputStream? = null
        var totalBytes = 0L
        val buffer = ByteArray(64 * 1024)

        for (entry in entries) {
            if (!isLegalEntryName(entry.name)) return PackageResult.UnsafePath(entry.name)
            if (entry.name in links) return PackageResult.SymbolicLink(entry.name)
            if (entry.isDirectory) continue
            fileNames += entry.name

            var entryBytes = 0L
            val manifestOut = if (entry.name == MANIFEST_ENTRY) ByteArrayOutputStream() else null
            archive.getInputStream(entry).use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    entryBytes += read
                    totalBytes += read
                    manifestOut?.write(buffer, 0, read)
                    if (entryBytes > MAX_FILE_BYTES) {
                        return PackageResult.FileTooLarge(entry.name, entryBytes)
                    }
                    if (totalBytes > MAX_TOTAL_BYTES) {
                        return PackageResult.PackageTooLarge(totalBytes)
                    }
                }
            }
            if (manifestOut != null) manifestBytes = manifestOut
        }

        val manifestJson = manifestBytes
            ?.let { String(it.toByteArray(), Charsets.UTF_8) }
            ?: return PackageResult.MissingManifest
        val manifest = parse(manifestJson) ?: return PackageResult.InvalidManifest
        if (!isSafeComponent(manifest.id) || !isSafeComponent(manifest.version)) {
            return PackageResult.InvalidManifest
        }
        val missing = referencedFiles(manifest).firstOrNull { it !in fileNames }
        return if (missing == null) {
            PackageResult.Success(manifest)
        } else {
            PackageResult.MissingFile(missing)
        }
    }

    /**
     * Entry names are relative to the package root: no absolute paths, no `..` or `.` segments,
     * no empty segments and no backslashes, so nothing can resolve outside the install directory.
     */
    private fun isLegalEntryName(name: String): Boolean {
        if (name.isEmpty() || name.startsWith("/") || '\\' in name) return false
        return name.removeSuffix("/").split('/').all { it.isNotEmpty() && it != "." && it != ".." }
    }

    /**
     * Names of entries whose external attributes mark them as symbolic links. java.util.zip does
     * not expose external attributes, so the central directory is read directly; entries are
     * matched to [ZipFile] entries by name, which is exact for the ASCII names plugins use.
     */
    private fun symlinkEntryNames(file: File): Set<String> {
        val names = mutableSetOf<String>()
        RandomAccessFile(file, "r").use { raf ->
            val size = raf.length()
            if (size < 22) return names
            val tailLength = minOf(size, 22L + 0xFFFFL).toInt()
            val tail = ByteArray(tailLength)
            raf.seek(size - tailLength)
            raf.readFully(tail)
            val eocd = findEndOfCentralDirectory(tail) ?: return names
            val entryCount = u16(tail, eocd + 10)
            val directorySize = u32(tail, eocd + 12)
            val directoryOffset = u32(tail, eocd + 16)
            if (directoryOffset + directorySize > size || directorySize > MAX_CENTRAL_DIRECTORY_BYTES) {
                return names
            }
            val directory = ByteArray(directorySize.toInt())
            raf.seek(directoryOffset)
            raf.readFully(directory)
            var position = 0
            repeat(entryCount) {
                if (position + 46 > directory.size ||
                    u32(directory, position) != CENTRAL_DIRECTORY_SIGNATURE
                ) {
                    return names
                }
                val nameLength = u16(directory, position + 28)
                val extraLength = u16(directory, position + 30)
                val commentLength = u16(directory, position + 32)
                val externalAttributes = u32(directory, position + 38)
                val nameStart = position + 46
                val nameEnd = nameStart + nameLength
                if (nameEnd + extraLength + commentLength > directory.size) return names
                val mode = (externalAttributes ushr 16).toInt() and 0xFFFF
                if (mode and S_IFMT == S_IFLNK) {
                    names += String(directory, nameStart, nameLength, Charsets.UTF_8)
                }
                position = nameEnd + extraLength + commentLength
            }
        }
        return names
    }

    /** Offset of the end-of-central-directory record inside [tail], or null when absent. */
    private fun findEndOfCentralDirectory(tail: ByteArray): Int? {
        var position = tail.size - 22
        while (position >= 0) {
            if (u32(tail, position) == EOCD_SIGNATURE &&
                position + 22 + u16(tail, position + 20) == tail.size
            ) {
                return position
            }
            position--
        }
        return null
    }

    private fun u16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun u32(bytes: ByteArray, offset: Int): Long =
        (bytes[offset].toLong() and 0xFF) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFF) shl 24)

    /** Every package file the manifest names: contributed data files and the scripts it runs. */
    private fun referencedFiles(manifest: PluginManifest): List<String> {
        val contributions = manifest.contributions
        return buildList {
            contributions.colorSchemes.forEach { add(it.file) }
            contributions.extraKeys.forEach { add(it.file) }
            contributions.terminalActions.forEach { action ->
                action.script?.let { script -> add(script) }
            }
            contributions.panels.forEach {
                add(it.schema)
                add(it.script)
            }
            contributions.infoRows.forEach { add(it.script) }
            contributions.runtimes.forEach {
                add(it.create)
                add(it.start)
                add(it.stop)
                add(it.status)
            }
            contributions.backgroundTasks.forEach { add(it.script) }
        }
    }

    /**
     * Unpacks every entry under [staging]. Paths were validated by [inspect]; the containment
     * check is repeated here because this is the step that writes files.
     */
    private fun extractEntries(zip: File, staging: Path) {
        ZipFile(zip).use { archive ->
            for (entry in Collections.list(archive.entries())) {
                val target = staging.resolve(entry.name).normalize()
                if (!target.startsWith(staging)) throw UnsafeEntryException(entry.name)
                if (entry.isDirectory) {
                    Files.createDirectories(target)
                } else {
                    Files.createDirectories(target.parent)
                    archive.getInputStream(entry).use { input ->
                        Files.copy(input, target, StandardCopyOption.REPLACE_EXISTING)
                    }
                }
            }
        }
    }

    private fun moveIntoPlace(staging: Path, target: Path) {
        try {
            Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(staging, target)
        }
    }

    /**
     * `current` names the version just installed; the version it replaces moves to `previous`
     * so [rollback] can find it. Reinstalling the same version leaves no rollback target.
     */
    private fun updatePointers(pluginDir: File, version: String) {
        val current = File(pluginDir, CURRENT_FILE)
        val previous = File(pluginDir, PREVIOUS_FILE)
        val old = if (current.isFile) current.readText().trim() else null
        if (old != null && old != version) {
            previous.writeText(old)
        } else {
            previous.delete()
        }
        current.writeText(version)
    }

    private fun pluginDirOrNull(pluginsRoot: File, id: String): File? =
        if (isSafeComponent(id)) File(pluginsRoot, id) else null

    private fun deleteTree(root: Path) {
        // NOFOLLOW: a symlink to a directory must be removed as a link, never walked into.
        if (Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            Files.newDirectoryStream(root).use { children ->
                for (child in children) deleteTree(child)
            }
        }
        Files.deleteIfExists(root)
    }

    /**
     * Ids and versions become directory names under the plugins root, so they are limited to a
     * conservative character set; the manifest parser already enforces stricter formats.
     */
    private fun isSafeComponent(name: String): Boolean =
        name != "." && name != ".." && SAFE_COMPONENT.matches(name)

    private class UnsafeEntryException(val entry: String) : Exception(entry)
}
