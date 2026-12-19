package dev.zerotermux.plugins.data

import android.util.Log
import dev.zerotermux.common.PathIcon
import dev.zerotermux.common.PathIconResult
import dev.zerotermux.common.deleteTree
import dev.zerotermux.plugins.PageRules
import dev.zerotermux.plugins.ExtraKeySpec
import dev.zerotermux.plugins.PluginDataFileKind
import dev.zerotermux.plugins.PluginManifest
import dev.zerotermux.plugins.PluginPageProblem
import dev.zerotermux.plugins.layout.TerminalLayoutCheck
import dev.zerotermux.plugins.layout.TerminalLayoutProblem
import dev.zerotermux.plugins.layout.TerminalLayoutTargets
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.FileSystems
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.util.Collections
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * `.ztplugin` packages: a zip archive with `plugin.json` at its root (doc/runtime.md, Plugins). Plugins
 * carry no Android code, so installing one means checking the archive, unpacking it under the
 * plugins root and tracking which version is current; running its scripts is the launcher's job.
 *
 * Versions live at `<pluginsRoot>/<id>/<version>` with `<id>/current` and `<id>/previous` as
 * plain text files naming versions, never symlinks. A fresh install keeps the previous version
 * on disk until [commit] confirms the new one works, and [rollback] points `current` back.
 */
internal object PluginPackages {

    private const val TAG = "PluginPackages"
    private const val MANIFEST_ENTRY = "plugin.json"
    private const val CURRENT_FILE = "current"
    private const val PREVIOUS_FILE = "previous"

    // Staging and replaced directories start with a dot so no semantic version can ever
    // collide with them; `current`/`previous` pointers only ever name plain version dirs.
    private const val STAGING_PREFIX = ".staging-"
    private const val REPLACED_PREFIX = ".replaced-"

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

    // ZipFile loads the whole central directory into memory before any entry check can run,
    // so its size is verified from the end-of-central-directory record first. 4 MiB covers
    // far more entries and longer names than the entry cap allows.
    private const val MAX_CENTRAL_DIRECTORY_BYTES = 4L * 1024 * 1024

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

        /** `plugin.json` declares a `schema` or `minAppVersion` newer than this app. */
        data class NewerAppRequired(val minAppVersion: Int) : PackageResult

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

        /** A contributed data file failed its format check; [path] names the package entry. */
        data class InvalidDataFile(val path: String, val kind: PluginDataFileKind) : PackageResult

        /**
         * A contributed page file failed component-model validation; [problems] names each
         * location inside the file, what is wrong and how to fix it.
         */
        data class InvalidPageFile(val path: String, val problems: List<PluginPageProblem>) : PackageResult

        /**
         * A `terminalLayouts[].file` cannot be drawn (protocol 3 spec 6.2); [problems] locate
         * each fault in the file, the first being the one to fix first.
         */
        data class InvalidLayoutFile(val path: String, val problems: List<TerminalLayoutProblem>) : PackageResult

        /** Any other filesystem or archive I/O failure. */
        data class IoError(val message: String) : PackageResult
    }

    /**
     * Checks [zip] without extracting it. Every entry path must stay inside the package root,
     * links are refused, the entry count and the decompressed sizes stay under the caps, and
     * every file the manifest references must be in the archive. [parse] turns the plugin.json
     * text into a [ManifestResult]; manifest validation itself belongs to the parser.
     */
    fun inspect(zip: File, parse: (String) -> ManifestResult): PackageResult {
        // The central directory is checked before ZipFile opens it: ZipFile would load all
        // of it into memory first, so an oversized or over-populated directory is rejected
        // here instead of risking an out-of-memory crash.
        centralDirectoryStats(zip)?.let { stats ->
            if (stats.first > MAX_ENTRIES) return PackageResult.TooManyEntries(stats.first)
            if (stats.second > MAX_CENTRAL_DIRECTORY_BYTES) {
                return PackageResult.PackageTooLarge(stats.second)
            }
        }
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
     * Zips the plugin directory [source] into [target] so the directory can go through the same
     * [inspect] and [install] checks as a picked `.ztplugin` file (debug builds import a folder
     * without packaging it first). Symbolic links are reported as [PackageResult.SymbolicLink]
     * instead of being followed, so a link cannot pull files from outside the folder into the
     * package. Nothing is checked here beyond that: the size and name rules belong to [inspect].
     * Returns null when [target] now holds the packed archive, otherwise the failure to report.
     */
    fun packDirectory(source: File, target: File): PackageResult? {
        val root = source.toPath()
        val entries = ArrayList<Pair<String, Path>>()
        var symbolicLink: String? = null
        try {
            Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (dir != root) entries += relativeName(root, dir) + "/" to dir
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    val name = relativeName(root, file)
                    if (attrs.isSymbolicLink) {
                        symbolicLink = name
                        return FileVisitResult.TERMINATE
                    }
                    if (!attrs.isRegularFile) throw IOException("not a regular file: $name")
                    entries += name to file
                    return FileVisitResult.CONTINUE
                }
            })
            symbolicLink?.let { return PackageResult.SymbolicLink(it) }
            if (entries.size > MAX_ENTRIES) return PackageResult.TooManyEntries(entries.size)
            ZipOutputStream(FileOutputStream(target)).use { zip ->
                for ((name, path) in entries) {
                    zip.putNextEntry(ZipEntry(name))
                    if (!name.endsWith("/")) Files.copy(path, zip)
                    zip.closeEntry()
                }
            }
            return null
        } catch (e: IOException) {
            return PackageResult.IoError(e.message ?: "cannot pack ${source.path}")
        } catch (e: RuntimeException) {
            return PackageResult.IoError(e.message ?: "cannot pack ${source.path}")
        }
    }

    private fun relativeName(root: Path, path: Path): String =
        root.relativize(path).joinToString("/") { it.toString() }

    /**
     * Installs a package that [inspect] accepts as `<pluginsRoot>/<id>/<version>`: entries are
     * unpacked into a dot-prefixed staging directory first and the directory is renamed into
     * place only when every file is written, so an interrupted install leaves no
     * half-installed version. `current` then names the new version while `previous` keeps the
     * one it replaced; the old version directory stays until [commit] or [rollback] resolves
     * the update. A same-version reinstall swaps the old directory aside first, so `current`
     * never names a missing directory for longer than one rename.
     */
    fun install(
        zip: File,
        pluginsRoot: File,
        parse: (String) -> ManifestResult,
    ): PackageResult {
        val inspected = inspect(zip, parse)
        if (inspected !is PackageResult.Success) return inspected
        val manifest = inspected.manifest

        val pluginDir = File(pluginsRoot, manifest.id)
        val stagingPath = pluginDir.toPath().resolve("$STAGING_PREFIX${manifest.version}")
        val targetPath = pluginDir.toPath().resolve(manifest.version)
        if (!deleteTree(stagingPath)) {
            return PackageResult.IoError("cannot prepare ${stagingPath}")
        }
        try {
            Files.createDirectories(stagingPath)
        } catch (e: IOException) {
            return PackageResult.IoError(e.message ?: "cannot prepare ${stagingPath}")
        } catch (e: RuntimeException) {
            return PackageResult.IoError(e.message ?: "cannot prepare ${stagingPath}")
        }

        val result = try {
            extractEntries(zip, stagingPath)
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
            deleteTree(stagingPath)
            // A plugin directory left empty by the failed install is removed again.
            if (pluginDir.isDirectory && pluginDir.listFiles()?.isEmpty() == true) {
                pluginDir.delete()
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
            val keep = readPointer(File(dir, CURRENT_FILE)) ?: return false
            if (!File(dir, keep).isDirectory) return false
            dir.listFiles()?.forEach { child ->
                if (child.isDirectory && child.name != keep && !deleteTree(child.toPath())) {
                    return false
                }
            }
            File(dir, PREVIOUS_FILE).delete()
            true
        } catch (e: IOException) {
            false
        }
    }

    /**
     * Points `current` of plugin [id] back at the version `previous` names and removes the
     * failed version's directory. Returns false when there is no rollback target or it does
     * not name an installed version.
     */
    fun rollback(pluginsRoot: File, id: String): Boolean {
        val dir = pluginDirOrNull(pluginsRoot, id) ?: return false
        return try {
            val previous = File(dir, PREVIOUS_FILE)
            if (!previous.isFile) return false
            val target = readPointer(previous) ?: return false
            if (!File(dir, target).isDirectory) return false
            val failed = readPointer(File(dir, CURRENT_FILE))
            writePointer(File(dir, CURRENT_FILE), target)
            previous.delete()
            // The version that was current is now unreferenced; drop it like commit would.
            if (failed != null && failed != target && isSafeComponent(failed)) {
                deleteTree(File(dir, failed).toPath())
            }
            true
        } catch (e: IOException) {
            false
        }
    }

    /**
     * Removes every installed version of [id] and its writable data directory. Returns false
     * when the plugin directory itself could not be removed; the data directory is kept too,
     * so the caller keeps the plugin's saved state and the next uninstall retries the whole
     * removal instead of letting a surviving plugin reappear with defaults.
     */
    fun uninstall(pluginsRoot: File, id: String, dataRoot: File): Boolean {
        if (!isSafeComponent(id)) return false
        val pluginGone = deleteTree(File(pluginsRoot, id).toPath())
        if (pluginGone) deleteTree(File(dataRoot, id).toPath())
        return pluginGone
    }

    /**
     * Startup reconciliation after crashes and rollbacks: finishes or undoes an interrupted
     * same-version reinstall, then removes every directory `current`/`previous` do not
     * reference — staging leftovers, replaced copies and versions rollback orphaned — plus
     * stray files and data directories whose plugin is gone entirely.
     */
    fun prune(pluginsRoot: File, dataRoot: File) {
        pluginsRoot.listFiles { file -> file.isDirectory }?.forEach { dir ->
            reconcilePluginDir(dir)
        }
        dataRoot.listFiles()?.forEach { child ->
            if (!File(pluginsRoot, child.name).isDirectory) deleteTree(child.toPath())
        }
    }

    private fun reconcilePluginDir(dir: File) {
        val currentFile = File(dir, CURRENT_FILE)
        val current = readPointer(currentFile)
        // An interrupted same-version reinstall leaves `current` naming a missing directory
        // while the new version waits under .staging-<v> or the old one under .replaced-<v>;
        // staging is only complete once the swap starts, so prefer finishing the install.
        if (current != null && !File(dir, current).isDirectory) {
            val staging = File(dir, "$STAGING_PREFIX$current")
            val replaced = File(dir, "$REPLACED_PREFIX$current")
            val target = File(dir, current)
            when {
                staging.isDirectory -> {
                    try {
                        Files.move(staging.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    } catch (e: IOException) {
                        Log.w(TAG, "plugin reconciliation could not promote ${staging.name}", e)
                    }
                    if (target.isDirectory) deleteTree(replaced.toPath())
                }
                replaced.isDirectory -> try {
                    Files.move(replaced.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
                } catch (e: IOException) {
                    Log.w(TAG, "plugin reconciliation could not restore ${replaced.name}", e)
                }
            }
        }
        val keep = setOfNotNull(current, readPointer(File(dir, PREVIOUS_FILE)))
            .filterTo(HashSet()) { File(dir, it).isDirectory }
        dir.listFiles()?.forEach { child ->
            when {
                child.name == CURRENT_FILE || child.name == PREVIOUS_FILE -> Unit
                child.isDirectory -> if (child.name !in keep) deleteTree(child.toPath())
                else -> child.delete()
            }
        }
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
        parse: (String) -> ManifestResult,
    ): PackageResult {
        if (archive.size() > MAX_ENTRIES) return PackageResult.TooManyEntries(archive.size())
        val entries = Collections.list(archive.entries())

        val links = centralDirectoryEntries(zip)
            ?.filterValues { it.mode and S_IFMT == S_IFLNK }
            ?.keys
            ?: emptySet()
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
        val manifest = when (val parsed = parse(manifestJson)) {
            is ManifestResult.Success -> parsed.manifest
            is ManifestResult.Failure -> return PackageResult.InvalidManifest
            is ManifestResult.NewerAppRequired -> return PackageResult.NewerAppRequired(parsed.minAppVersion)
        }
        if (!isSafeComponent(manifest.id) || !isSafeComponent(manifest.version)) {
            return PackageResult.InvalidManifest
        }
        val missing = referencedFiles(manifest).firstOrNull { it !in fileNames }
        if (missing != null) return PackageResult.MissingFile(missing)
        return validateDataFiles(archive, manifest) ?: PackageResult.Success(manifest)
    }

    /**
     * Content checks for the contributed data files, run with the same parsers the
     * runtime uses so an installed package always yields working contributions: any
     * failure rejects the whole package (doc/plugins.md, install checks).
     */
    private fun validateDataFiles(archive: ZipFile, manifest: PluginManifest): PackageResult? {
        val contributions = manifest.contributions
        contributions.colorSchemes.forEach { scheme ->
            // Script-sourced schemes generate their data per environment; only file sources
            // have static content to check here.
            val file = scheme.file ?: return@forEach
            if (PluginDataFiles.parseColorScheme(entryText(archive, file) ?: "") == null) {
                return PackageResult.InvalidDataFile(file, PluginDataFileKind.ColorScheme)
            }
        }
        contributions.extraKeys.forEach { keys ->
            val file = keys.file ?: return@forEach
            if (PluginDataFiles.parseKeyLayout(entryText(archive, file) ?: "") == null) {
                return PackageResult.InvalidDataFile(file, PluginDataFileKind.KeyLayout)
            }
        }
        contributions.panels.forEach { panel ->
            if (PluginDataFiles.parsePanelSchema(entryText(archive, panel.schema) ?: "") == null) {
                return PackageResult.InvalidDataFile(panel.schema, PluginDataFileKind.PanelSchema)
            }
        }
        if (contributions.pages.isNotEmpty()) {
            val targets = (contributions.panels.map { it.id } + contributions.pages.map { it.id }).toSet()
            contributions.pages.forEach { page ->
                when (val parsed = PluginPages.parse(
                    entryText(archive, page.file) ?: "",
                    targets,
                    PageRules.forSchema(manifest.schema),
                )) {
                    is PluginPages.PageResult.Success -> Unit
                    is PluginPages.PageResult.Failure ->
                        return PackageResult.InvalidPageFile(page.file, parsed.problems)
                }
            }
        }
        // A package layout either draws or the package is refused: only layouts a program
        // pushes are checked as they arrive and fall back on the option instead.
        if (contributions.terminalLayouts.isNotEmpty()) {
            val targets = TerminalLayoutTargets((contributions.panels.map { it.id } + contributions.pages.map { it.id }).toSet())
            contributions.terminalLayouts.forEach { layout ->
                val check = TerminalLayouts.check(entryText(archive, layout.file) ?: "", targets)
                if (check is TerminalLayoutCheck.Invalid) {
                    logWarn(
                        "plugin ${manifest.id} layout '${layout.file}' cannot be drawn: " +
                            check.problems.joinToString { "${it.kind} at ${it.path.ifEmpty { "(document)" }}" },
                    )
                    return PackageResult.InvalidLayoutFile(layout.file, check.problems)
                }
            }
        }
        // Invalid or missing icon files are logged with the concrete reason; the plugin still
        // installs and falls back to its initial avatar.
        manifest.icon?.let { iconPath ->
            val svg = entryText(archive, iconPath)
            if (svg == null) {
                logWarn("plugin ${manifest.id} icon '$iconPath' is missing in package")
            } else {
                when (val parsed = PathIcon.parse(svg)) {
                    is PathIconResult.Success -> Unit
                    is PathIconResult.Invalid ->
                        logWarn("plugin ${manifest.id} icon '$iconPath' is invalid: ${parsed.reason}")
                }
            }
        }
        return null
    }

    private fun logWarn(message: String) {
        try {
            Log.w(TAG, message)
        } catch (_: RuntimeException) {
            // Unit tests run against android.jar stubs where Log.w throws.
        }
    }

    /** The text of a package entry already verified present by [referencedFiles]; null when unreadable as text. */
    private fun entryText(archive: ZipFile, path: String): String? =
        archive.getEntry(path)?.let { entry ->
            archive.getInputStream(entry).use { it.readBytes().toString(Charsets.UTF_8) }
        }

    /**
     * Entry names are relative to the package root: no absolute paths, no `..` or `.` segments,
     * no empty segments and no backslashes, so nothing can resolve outside the install directory.
     */
    private fun isLegalEntryName(name: String): Boolean {
        if (name.isEmpty() || name.startsWith("/") || '\\' in name) return false
        return name.removeSuffix("/").split('/').all { it.isNotEmpty() && it != "." && it != ".." }
    }

    /** What one central-directory record says about its entry: the Unix mode and its host OS. */
    private class CentralEntry(val mode: Int, val unixMade: Boolean)

    /**
     * Per-entry data read from the central directory, keyed by entry name; null when the
     * directory cannot be parsed (java.util.zip does not expose external attributes, so the
     * records are read directly). Names match [ZipFile] entries exactly for the ASCII names
     * plugins use.
     */
    private fun centralDirectoryEntries(file: File): Map<String, CentralEntry>? {
        val stats = centralDirectoryStats(file) ?: return null
        val (entryCount, directorySize, directoryOffset) = stats
        if (directorySize > MAX_CENTRAL_DIRECTORY_BYTES) return null
        val entries = HashMap<String, CentralEntry>(entryCount)
        RandomAccessFile(file, "r").use { raf ->
            val directory = ByteArray(directorySize.toInt())
            raf.seek(directoryOffset)
            raf.readFully(directory)
            var position = 0
            repeat(entryCount) {
                if (position + 46 > directory.size ||
                    u32(directory, position) != CENTRAL_DIRECTORY_SIGNATURE
                ) {
                    return null
                }
                val nameLength = u16(directory, position + 28)
                val extraLength = u16(directory, position + 30)
                val commentLength = u16(directory, position + 32)
                val madeByUnix = directory[position + 5].toInt() == 3
                val externalAttributes = u32(directory, position + 38)
                val nameStart = position + 46
                val nameEnd = nameStart + nameLength
                if (nameEnd + extraLength + commentLength > directory.size) return null
                val mode = (externalAttributes ushr 16).toInt() and 0xFFFF
                entries[String(directory, nameStart, nameLength, Charsets.UTF_8)] =
                    CentralEntry(mode, madeByUnix)
                position = nameEnd + extraLength + commentLength
            }
        }
        return entries
    }

    /**
     * Entry count, directory size and offset from the end-of-central-directory record, or
     * null when the archive has none (then [ZipFile] reports the problem itself). Used to
     * reject oversized directories before [ZipFile] loads them into memory.
     */
    private fun centralDirectoryStats(file: File): Triple<Int, Long, Long>? {
        RandomAccessFile(file, "r").use { raf ->
            val size = raf.length()
            if (size < 22) return null
            val tailLength = minOf(size, 22L + 0xFFFFL).toInt()
            val tail = ByteArray(tailLength)
            raf.seek(size - tailLength)
            raf.readFully(tail)
            val eocd = findEndOfCentralDirectory(tail) ?: return null
            val entryCount = u16(tail, eocd + 10)
            val directorySize = u32(tail, eocd + 12)
            val directoryOffset = u32(tail, eocd + 16)
            if (directoryOffset + directorySize > size) return null
            return Triple(entryCount, directorySize, directoryOffset)
        }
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

    /** Every package file the manifest names: contributed data files, page files and the scripts it runs. */
    private fun referencedFiles(manifest: PluginManifest): List<String> {
        val contributions = manifest.contributions
        return buildList {
            contributions.colorSchemes.forEach {
                it.file?.let { file -> add(file) }
                it.script?.let { script -> add(script) }
            }
            contributions.extraKeys.forEach {
                it.file?.let { file -> add(file) }
                it.script?.let { script -> add(script) }
            }
            contributions.extraKeyAdditions.forEach { addition ->
                addition.keys.forEach { key ->
                    if (key is ExtraKeySpec.Script) add(key.script)
                }
            }
            contributions.terminalActions.forEach { action ->
                action.script?.let { script -> add(script) }
            }
            contributions.environmentActions.forEach { action ->
                action.script?.let { script -> add(script) }
            }
            contributions.panels.forEach {
                add(it.schema)
                add(it.script)
            }
            contributions.pages.forEach {
                add(it.file)
                add(it.script)
            }
            contributions.terminalLayouts.forEach { add(it.file) }
            contributions.infoRows.forEach { add(it.script) }
            contributions.runtimes.forEach {
                add(it.create)
                add(it.start)
                add(it.stop)
                add(it.status)
            }
            contributions.backgroundTasks.forEach { add(it.script) }
            contributions.services.forEach { add(it.script) }
            contributions.mcpTools.forEach { add(it.script) }
            contributions.hooks.values.forEach { add(it) }
            contributions.onBoot.forEach { add(it.script) }
            contributions.terminalStatus?.let { add(it.script) }
            manifest.exports.forEach { add(it.script) }
            contributions.program?.let { add(it.script) }
            manifest.intercepts.forEach { it.script?.let { script -> add(script) } }
            // A handler the program serves (schema 3 `program: true`) has no script file.
        }.filter { it.isNotEmpty() }
    }

    /**
     * Unpacks every entry under [staging]. Paths were validated by [inspect]; the containment
     * check is repeated here because this is the step that writes files.
     */
    private fun extractEntries(zip: File, staging: Path) {
        val modes = centralDirectoryEntries(zip)
        val permissions = mutableListOf<Pair<String, Int?>>()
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
                permissions += entry.name to modes?.get(entry.name)?.permissionBits()
            }
        }
        // Permissions go on last: a read-only directory mode must not block its own children.
        if (POSIX_SUPPORTED) {
            permissions.sortedBy { (name, _) -> name.count { c -> c == '/' } }
                .forEach { (name, bits) -> if (bits != null) applyPermissions(staging.resolve(name), bits) }
        }
    }

    /** Permission bits of a Unix-made central-directory entry; null for other archive hosts. */
    private fun CentralEntry.permissionBits(): Int? =
        if (unixMade) mode and 0x1FF else null

    private fun applyPermissions(target: Path, bits: Int) {
        val permissions = buildSet {
            if (bits and 0x100 != 0) add(PosixFilePermission.OWNER_READ)
            if (bits and 0x080 != 0) add(PosixFilePermission.OWNER_WRITE)
            if (bits and 0x040 != 0) add(PosixFilePermission.OWNER_EXECUTE)
            if (bits and 0x020 != 0) add(PosixFilePermission.GROUP_READ)
            if (bits and 0x010 != 0) add(PosixFilePermission.GROUP_WRITE)
            if (bits and 0x008 != 0) add(PosixFilePermission.GROUP_EXECUTE)
            if (bits and 0x004 != 0) add(PosixFilePermission.OTHERS_READ)
            if (bits and 0x002 != 0) add(PosixFilePermission.OTHERS_WRITE)
            if (bits and 0x001 != 0) add(PosixFilePermission.OTHERS_EXECUTE)
        }
        Files.setPosixFilePermissions(target, permissions)
    }

    /**
     * Staging sits next to the target on the same filesystem, so the rename is always atomic.
     * When the target already exists — a same-version reinstall — it moves aside first so
     * `current` never names a missing directory for longer than the two renames; a crash
     * between them is finished or undone by [prune] on the next start.
     */
    private fun moveIntoPlace(staging: Path, target: Path) {
        if (!Files.exists(target)) {
            Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE)
            return
        }
        val replaced = target.resolveSibling("$REPLACED_PREFIX${target.fileName}")
        if (!deleteTree(replaced)) throw IOException("cannot remove ${replaced}")
        Files.move(target, replaced, StandardCopyOption.ATOMIC_MOVE)
        try {
            Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: Exception) {
            try {
                Files.move(replaced, target, StandardCopyOption.ATOMIC_MOVE)
            } catch (restore: Exception) {
                // The install error still propagates, but a failed restore leaves the
                // previous version stranded as `.replaced-`: log it so the lost rollback
                // target is explainable instead of silent.
                Log.w(TAG, "plugin version ${target.fileName} could not be restored after a failed install", restore)
            }
            throw e
        }
        // Janitorial only: the new version is already in place, a leftover is pruned later.
        deleteTree(replaced)
    }


    /**
     * `current` names the version just installed; the version it replaces moves to `previous`
     * so [rollback] can find it. Reinstalling the same version leaves no rollback target.
     * Pointer files are written through a temporary file and an atomic rename, so a crash
     * never leaves a truncated pointer behind.
     */
    private fun updatePointers(pluginDir: File, version: String) {
        val old = readPointer(File(pluginDir, CURRENT_FILE))
        if (old != null && old != version) {
            writePointer(File(pluginDir, PREVIOUS_FILE), old)
        } else {
            File(pluginDir, PREVIOUS_FILE).delete()
        }
        writePointer(File(pluginDir, CURRENT_FILE), version)
    }

    /** The pointer file's content when it names a safe directory, else null. */
    private fun readPointer(file: File): String? {
        if (!file.isFile) return null
        return file.readText().trim().takeIf(::isSafeComponent)
    }

    private fun writePointer(file: File, content: String) {
        // Unique per write, so two writers can never rename each other's half-written file.
        val temp = File.createTempFile(".${file.name}.", ".tmp", file.parentFile)
        temp.writeText(content)
        // The temporary file sits beside the pointer, so the rename never crosses filesystems.
        try {
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    private fun pluginDirOrNull(pluginsRoot: File, id: String): File? =
        if (isSafeComponent(id)) File(pluginsRoot, id) else null

    /**
     * Ids and versions become directory names under the plugins root, so they start with a
     * letter or digit — never a dot, which keeps `.staging-`/`.replaced-` out of reach — and
     * stay in a conservative character set; the manifest parser enforces stricter formats.
     */
    private fun isSafeComponent(name: String): Boolean =
        name.isNotEmpty() && name.first().isLetterOrDigit() && SAFE_COMPONENT.matches(name)

    private val POSIX_SUPPORTED =
        FileSystems.getDefault().supportedFileAttributeViews().contains("posix")

    private class UnsafeEntryException(val entry: String) : Exception(entry)
}
