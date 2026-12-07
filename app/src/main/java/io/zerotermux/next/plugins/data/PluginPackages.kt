package io.zerotermux.next.plugins.data

import io.zerotermux.next.plugins.PluginManifest
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Collections
import java.util.zip.ZipException
import java.util.zip.ZipFile

/**
 * `.ztplugin` packages: a zip archive with `plugin.json` at its root (decision 0020). Plugins
 * carry no Android code, so installing one means checking the archive, unpacking it under the
 * plugins root and tracking which version is current; running its scripts is the launcher’s job.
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
            contributions.terminalActions.forEach { it.script?.let(::add) }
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
     * Ids and versions become directory names under the plugins root, so they are limited to a
     * conservative character set; the manifest parser already enforces stricter formats.
     */
    private fun isSafeComponent(name: String): Boolean =
        name != "." && name != ".." && SAFE_COMPONENT.matches(name)
}
