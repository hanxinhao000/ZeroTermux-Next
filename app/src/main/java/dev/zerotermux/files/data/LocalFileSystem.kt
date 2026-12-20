package dev.zerotermux.files.data

import android.system.ErrnoException
import android.system.OsConstants
import dev.zerotermux.common.deleteTree
import dev.zerotermux.common.listDirEntries
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.data.environmentRootfsDir
import dev.zerotermux.environment.data.termuxHomeDir
import dev.zerotermux.environment.data.termuxPrefixDir
import dev.zerotermux.files.FileEntry
import dev.zerotermux.files.FileFailure
import dev.zerotermux.files.FileKind
import dev.zerotermux.files.FileOperationException
import java.io.File
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * [FileSystem] backed by local host directories mapped from display path prefixes.
 *
 * Every path is normalized and walked segment-by-segment so operations cannot escape the
 * mapped host directories through "..", unmapped prefixes, or symlink parent directories.
 */
internal class LocalFileSystem(
    mounts: Map<String, File>,
    override val top: String,
    private val startDirectory: suspend LocalFileSystem.() -> String,
    private val guestSymlinkSemantics: Boolean = false,
    private val virtualDirectories: Set<String> = emptySet(),
    private val protectedPaths: Set<String> = emptySet(),
    private val busy: () -> Boolean = { false },
) : FileSystem {

    private data class Mount(val prefix: String, val root: Path)

    private val mounts: List<Mount> = mounts.entries
        .map { (prefix, dir) -> Mount(normalizePrefix(prefix), dir.toPath()) }
        .sortedByDescending { it.prefix.length }

    override suspend fun start(): String = withContext(Dispatchers.IO) {
        startDirectory()
    }

    override suspend fun list(directory: String): List<FileEntry> = withContext(Dispatchers.IO) {
        val normalized = normalizeDisplayPath(directory)
            ?: throw FileOperationException(FileFailure.NotFound, "Path outside tree: $directory")
        if (normalized in virtualDirectories) {
            return@withContext listVirtualDirectory(normalized)
        }
        val hostDir = resolveExisting(normalized, followLastSymlink = true)
            ?: throw FileOperationException(FileFailure.NotFound, "Directory not found: $directory")
        if (!Files.isDirectory(hostDir, LinkOption.NOFOLLOW_LINKS)) {
            throw FileOperationException(FileFailure.Failed, "Not a directory: $directory")
        }
        if (!Files.isReadable(hostDir)) {
            throw FileOperationException(FileFailure.PermissionDenied, "Cannot read directory: $directory")
        }
        val children = listDirEntries(hostDir)
        children.mapNotNull { child ->
            val name = child.fileName?.toString() ?: return@mapNotNull null
            val childDisplay = childPath(normalized, name)
            readEntry(child, childDisplay, name)
        }
    }

    override suspend fun stat(path: String): FileEntry? = withContext(Dispatchers.IO) {
        val normalized = normalizeDisplayPath(path) ?: return@withContext null
        if (normalized in virtualDirectories) {
            val name = normalized.substringAfterLast('/').ifEmpty { "/" }
            return@withContext FileEntry(
                name = name,
                path = normalized,
                kind = FileKind.Directory,
                sizeBytes = null,
                modifiedAt = null,
            )
        }
        val hostPath = resolveExisting(normalized, followLastSymlink = false) ?: return@withContext null
        val name = if (normalized == "/") "/" else normalized.substringAfterLast('/')
        readEntry(hostPath, normalized, name)
    }

    override suspend fun makeDirectory(path: String) = withContext(Dispatchers.IO) {
        requireNotBusy()
        val normalized = normalizeDisplayPath(path)
            ?: throw FileOperationException(FileFailure.NotFound, "Path outside tree: $path")
        checkWritableTarget(normalized)
        val name = normalized.substringAfterLast('/')
        if (!isValidFileName(name)) {
            throw FileOperationException(FileFailure.InvalidName, "Invalid directory name: $name")
        }
        val hostTarget = resolveForCreate(normalized)
        try {
            Files.createDirectory(hostTarget)
        } catch (e: IOException) {
            throw mapIoException(e, "Failed to create directory: $path")
        } catch (e: SecurityException) {
            throw FileOperationException(FileFailure.PermissionDenied, "Permission denied: $path", e)
        }
        Unit
    }

    override suspend fun rename(path: String, target: String) = withContext(Dispatchers.IO) {
        requireNotBusy()
        val srcNorm = normalizeDisplayPath(path)
            ?: throw FileOperationException(FileFailure.NotFound, "Path outside tree: $path")
        val dstNorm = normalizeDisplayPath(target)
            ?: throw FileOperationException(FileFailure.NotFound, "Path outside tree: $target")
        if (srcNorm in protectedPaths || srcNorm in virtualDirectories) {
            throw FileOperationException(FileFailure.PermissionDenied, "Cannot rename protected path: $path")
        }
        checkWritableTarget(dstNorm)
        val dstName = dstNorm.substringAfterLast('/')
        if (!isValidFileName(dstName)) {
            throw FileOperationException(FileFailure.InvalidName, "Invalid target name: $dstName")
        }
        val hostSrc = resolveExisting(srcNorm, followLastSymlink = false)
            ?: throw FileOperationException(FileFailure.NotFound, "Source not found: $path")
        val hostDst = resolveForCreate(dstNorm)
        if (Files.exists(hostDst, LinkOption.NOFOLLOW_LINKS)) {
            throw FileOperationException(FileFailure.AlreadyExists, "Target already exists: $target")
        }
        try {
            Files.move(hostSrc, hostDst)
        } catch (e: IOException) {
            throw mapIoException(e, "Failed to rename $path to $target")
        } catch (e: SecurityException) {
            throw FileOperationException(FileFailure.PermissionDenied, "Permission denied renaming $path", e)
        }
        Unit
    }

    override suspend fun delete(path: String, onRemoved: (String) -> Unit) = withContext(Dispatchers.IO) {
        requireNotBusy()
        val normalized = normalizeDisplayPath(path)
            ?: throw FileOperationException(FileFailure.NotFound, "Path outside tree: $path")
        if (normalized in protectedPaths || normalized in virtualDirectories) {
            throw FileOperationException(FileFailure.PermissionDenied, "Cannot delete protected path: $path")
        }
        val hostTarget = resolveExisting(normalized, followLastSymlink = false)
            ?: throw FileOperationException(FileFailure.NotFound, "Path not found: $path")
        val name = normalized.substringAfterLast('/')
        if (!deleteTree(hostTarget)) {
            throw FileOperationException(FileFailure.PermissionDenied, "Failed to delete: $path")
        }
        onRemoved(name)
    }

    override suspend fun makeLink(path: String, target: String) = withContext(Dispatchers.IO) {
        requireNotBusy()
        val normalized = normalizeDisplayPath(path)
            ?: throw FileOperationException(FileFailure.NotFound, "Path outside tree: $path")
        checkWritableTarget(normalized)
        val name = normalized.substringAfterLast('/')
        if (!isValidFileName(name)) {
            throw FileOperationException(FileFailure.InvalidName, "Invalid link name: $name")
        }
        val hostLink = resolveForCreate(normalized)
        try {
            Files.createSymbolicLink(hostLink, FileSystems.getDefault().getPath(target))
        } catch (e: IOException) {
            throw mapIoException(e, "Failed to create link: $path")
        } catch (e: SecurityException) {
            throw FileOperationException(FileFailure.PermissionDenied, "Permission denied: $path", e)
        } catch (e: UnsupportedOperationException) {
            throw FileOperationException(FileFailure.Failed, "Symbolic links not supported", e)
        }
        Unit
    }

    override suspend fun read(path: String, sink: suspend (ByteArray, Int) -> Unit): Long = withContext(Dispatchers.IO) {
        val normalized = normalizeDisplayPath(path)
            ?: throw FileOperationException(FileFailure.NotFound, "Path outside tree: $path")
        if (normalized in virtualDirectories) {
            throw FileOperationException(FileFailure.Failed, "Cannot read directory: $path")
        }
        val hostFile = resolveExisting(normalized, followLastSymlink = false)
            ?: throw FileOperationException(FileFailure.NotFound, "File not found: $path")
        if (!Files.isRegularFile(hostFile, LinkOption.NOFOLLOW_LINKS)) {
            throw FileOperationException(FileFailure.Failed, "Not a regular file: $path")
        }
        var total = 0L
        val buffer = ByteArray(IO_BUFFER_SIZE)
        try {
            Files.newInputStream(hostFile).use { input ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (n > 0) {
                        sink(buffer, n)
                        total += n
                    }
                }
            }
        } catch (e: IOException) {
            throw mapIoException(e, "Failed to read file: $path")
        } catch (e: SecurityException) {
            throw FileOperationException(FileFailure.PermissionDenied, "Permission denied reading: $path", e)
        }
        total
    }

    override suspend fun write(
        path: String,
        executable: Boolean,
        source: suspend (suspend (ByteArray, Int) -> Unit) -> Unit,
    ) = withContext(Dispatchers.IO) {
        requireNotBusy()
        val normalized = normalizeDisplayPath(path)
            ?: throw FileOperationException(FileFailure.NotFound, "Path outside tree: $path")
        checkWritableTarget(normalized)
        val name = normalized.substringAfterLast('/')
        if (!isValidFileName(name)) {
            throw FileOperationException(FileFailure.InvalidName, "Invalid file name: $name")
        }
        val hostTarget = resolveForCreate(normalized)
        val parentDir = hostTarget.parent
            ?: throw FileOperationException(FileFailure.NotFound, "Missing parent directory: $path")
        val tempFile = try {
            Files.createTempFile(parentDir, ".zt-tmp-", ".part")
        } catch (e: IOException) {
            throw mapIoException(e, "Failed to create temporary file for: $path")
        } catch (e: SecurityException) {
            throw FileOperationException(FileFailure.PermissionDenied, "Permission denied: $path", e)
        }
        var committed = false
        try {
            Files.newOutputStream(tempFile).use { out ->
                source { bytes, length ->
                    currentCoroutineContext().ensureActive()
                    if (length > 0) {
                        out.write(bytes, 0, length)
                    }
                }
                out.flush()
            }
            applyExecutableBit(tempFile, executable)
            currentCoroutineContext().ensureActive()
            try {
                Files.move(
                    tempFile,
                    hostTarget,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tempFile, hostTarget, StandardCopyOption.REPLACE_EXISTING)
            }
            committed = true
        } catch (e: IOException) {
            throw mapIoException(e, "Failed to write file: $path")
        } catch (e: SecurityException) {
            throw FileOperationException(FileFailure.PermissionDenied, "Permission denied writing: $path", e)
        } finally {
            if (!committed) {
                deleteQuietly(tempFile)
            }
        }
    }

    override fun canCreateIn(directory: String): Boolean =
        normalizeDisplayPath(directory)?.let { it !in virtualDirectories } ?: false

    override fun canChange(path: String): Boolean =
        normalizeDisplayPath(path)?.let { it !in protectedPaths && it !in virtualDirectories } ?: false

    private fun requireNotBusy() {
        if (busy()) {
            throw FileOperationException(FileFailure.Busy, "Environment is busy")
        }
    }

    private fun checkWritableTarget(normalized: String) {
        if (normalized in protectedPaths || normalized in virtualDirectories) {
            throw FileOperationException(FileFailure.PermissionDenied, "Path is read-only: $normalized")
        }
        val parent = parentPath(normalized)
        if (parent in virtualDirectories) {
            throw FileOperationException(
                FileFailure.PermissionDenied,
                "Cannot create entries in virtual directory: $parent",
            )
        }
    }

    private fun listVirtualDirectory(virtualPath: String): List<FileEntry> {
        val prefix = if (virtualPath == "/") "/" else "$virtualPath/"
        val children = mounts.mapNotNull { mount ->
            if (!mount.prefix.startsWith(prefix)) return@mapNotNull null
            val remainder = mount.prefix.removePrefix(prefix)
            if (remainder.isEmpty() || '/' in remainder) return@mapNotNull null
            mount.prefix to remainder
        }.distinctBy { it.first }
        return children.mapNotNull { (childDisplay, name) ->
            val host = resolveExisting(childDisplay, followLastSymlink = false) ?: return@mapNotNull null
            readEntry(host, childDisplay, name)
        }
    }

    private fun readEntry(hostPath: Path, displayPath: String, name: String): FileEntry? {
        val attrs = try {
            Files.readAttributes(hostPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: IOException) {
            return null
        } catch (_: SecurityException) {
            return null
        }
        val kind = when {
            attrs.isSymbolicLink -> FileKind.Link
            attrs.isDirectory -> FileKind.Directory
            attrs.isRegularFile -> FileKind.File
            else -> FileKind.Other
        }
        val linkTarget = if (kind == FileKind.Link) {
            try {
                Files.readSymbolicLink(hostPath).toString()
            } catch (_: IOException) {
                null
            } catch (_: SecurityException) {
                null
            }
        } else {
            null
        }
        val linkToDirectory = if (kind == FileKind.Link && linkTarget != null) {
            resolvesLinkToDirectory(displayPath, linkTarget)
        } else {
            false
        }
        val executable = if (kind == FileKind.File) {
            hasOwnerExecuteBit(hostPath)
        } else {
            false
        }
        return FileEntry(
            name = name,
            path = displayPath,
            kind = kind,
            sizeBytes = if (kind == FileKind.File) attrs.size() else null,
            modifiedAt = attrs.lastModifiedTime().toMillis(),
            linkTarget = linkTarget,
            linkToDirectory = linkToDirectory,
            mountPoint = false,
            executable = executable,
        )
    }

    private fun resolvesLinkToDirectory(linkDisplayPath: String, linkTarget: String): Boolean {
        val resolvedTarget = resolveSymlinkDisplayTarget(linkDisplayPath, linkTarget) ?: return false
        if (resolvedTarget in virtualDirectories) return true
        val host = resolveExisting(resolvedTarget, followLastSymlink = true) ?: return false
        return Files.isDirectory(host, LinkOption.NOFOLLOW_LINKS)
    }

    private fun resolveForCreate(normalized: String): Path {
        val parentDisplay = parentPath(normalized)
        if (parentDisplay == normalized) {
            throw FileOperationException(FileFailure.PermissionDenied, "Cannot create root: $normalized")
        }
        val name = normalized.substringAfterLast('/')
        val parentMount = findMount(parentDisplay)
            ?: throw FileOperationException(FileFailure.NotFound, "Parent outside tree: $parentDisplay")
        val parentHost = resolveExisting(parentDisplay, followLastSymlink = true)
            ?: throw FileOperationException(FileFailure.NotFound, "Parent directory not found: $parentDisplay")
        if (!Files.isDirectory(parentHost, LinkOption.NOFOLLOW_LINKS)) {
            throw FileOperationException(FileFailure.NotFound, "Parent is not a directory: $parentDisplay")
        }
        val mountRealRoot = realPathOrNull(parentMount.root)
            ?: throw FileOperationException(FileFailure.NotFound, "Mount root not found: ${parentMount.prefix}")
        val parentReal = realPathOrNull(parentHost)
            ?: throw FileOperationException(FileFailure.NotFound, "Parent directory not found: $parentDisplay")
        if (!parentReal.startsWith(mountRealRoot)) {
            throw FileOperationException(FileFailure.NotFound, "Parent escapes tree: $parentDisplay")
        }
        return resolveSegment(parentHost, name)
    }

    /**
     * The host file [displayPath] names once links are followed by this tree's rules, or null when
     * it leaves every mount or does not exist. For callers that must hand a real file to the system,
     * such as a content provider.
     */
    fun hostFileOf(displayPath: String): File? {
        val normalized = normalizeDisplayPath(displayPath) ?: return null
        return resolveExisting(normalized, followLastSymlink = true)?.toFile()
    }

    private fun resolveExisting(displayPath: String, followLastSymlink: Boolean): Path? {
        var currentDisplay = displayPath
        var depth = 0
        while (true) {
            val mount = findMount(currentDisplay) ?: return null
            val mountRealRoot = realPathOrNull(mount.root) ?: return null
            if (currentDisplay == mount.prefix) {
                return mountRealRoot
            }
            val relative = if (mount.prefix == "/") {
                currentDisplay.removePrefix("/")
            } else {
                currentDisplay.removePrefix("${mount.prefix}/")
            }
            val segments = if (relative.isEmpty()) emptyList() else relative.split('/')
            var currentHost = mountRealRoot
            var traversedDisplay = mount.prefix
            var redirected: String? = null
            for (i in segments.indices) {
                val seg = segments[i]
                val isLast = i == segments.lastIndex
                val nextHost = resolveSegment(currentHost, seg)
                val nextDisplay = childPath(traversedDisplay, seg)
                if (!Files.exists(nextHost, LinkOption.NOFOLLOW_LINKS)) {
                    return null
                }
                if (!isLast || followLastSymlink) {
                    if (Files.isSymbolicLink(nextHost)) {
                        depth++
                        if (depth > MAX_SYMLINK_DEPTH) return null
                        val rawTarget = try {
                            Files.readSymbolicLink(nextHost).toString()
                        } catch (_: IOException) {
                            return null
                        } catch (_: SecurityException) {
                            return null
                        }
                        val targetDisplay = resolveSymlinkDisplayTarget(nextDisplay, rawTarget) ?: return null
                        val remaining = segments.subList(i + 1, segments.size)
                        redirected = if (remaining.isEmpty()) {
                            targetDisplay
                        } else {
                            remaining.fold(targetDisplay) { acc, s -> childPath(acc, s) }
                        }
                        break
                    }
                    if (!isLast && !Files.isDirectory(nextHost, LinkOption.NOFOLLOW_LINKS)) {
                        return null
                    }
                }
                currentHost = nextHost
                traversedDisplay = nextDisplay
            }
            if (redirected != null) {
                currentDisplay = redirected
                continue
            }
            val parentReal = realPathOrNull(currentHost.parent ?: currentHost) ?: return null
            if (!parentReal.startsWith(mountRealRoot)) return null
            return currentHost
        }
    }

    private fun resolveSegment(parentDir: Path, name: String): Path {
        val direct = parentDir.resolve(name)
        if (Files.exists(direct, LinkOption.NOFOLLOW_LINKS) || '\uFFFD' !in name) {
            return direct
        }
        // Fallback for non-UTF-8 dirent names whose String representation contains U+FFFD.
        return listDirEntries(parentDir).firstOrNull { it.fileName?.toString() == name } ?: direct
    }

    private fun resolveSymlinkDisplayTarget(linkDisplayPath: String, rawTarget: String): String? {
        if (rawTarget.isEmpty() || '\u0000' in rawTarget) return null
        val baseSegments = if (rawTarget.startsWith("/")) {
            mutableListOf()
        } else {
            val parent = parentPath(linkDisplayPath)
            if (parent == "/") mutableListOf() else parent.removePrefix("/").split('/').toMutableList()
        }
        for (seg in rawTarget.split('/')) {
            when (seg) {
                "", "." -> Unit
                ".." -> {
                    if (baseSegments.isNotEmpty()) {
                        baseSegments.removeAt(baseSegments.lastIndex)
                    } else if (!guestSymlinkSemantics) {
                        return null
                    }
                }
                else -> baseSegments.add(seg)
            }
        }
        val normalizedTarget = if (baseSegments.isEmpty()) "/" else baseSegments.joinToString("/", prefix = "/")
        if (!guestSymlinkSemantics && findMount(normalizedTarget) == null && normalizedTarget !in virtualDirectories) {
            return null
        }
        return normalizedTarget
    }

    private fun findMount(normalizedDisplay: String): Mount? =
        mounts.firstOrNull { mount ->
            normalizedDisplay == mount.prefix ||
                (mount.prefix == "/" && normalizedDisplay.startsWith("/")) ||
                normalizedDisplay.startsWith("${mount.prefix}/")
        }

    private fun normalizeDisplayPath(path: String): String? {
        if (!path.startsWith("/") || '\u0000' in path) return null
        val segments = mutableListOf<String>()
        for (seg in path.split('/')) {
            when (seg) {
                "", "." -> Unit
                ".." -> {
                    if (segments.isEmpty()) return null
                    segments.removeAt(segments.lastIndex)
                }
                else -> segments.add(seg)
            }
        }
        return if (segments.isEmpty()) "/" else segments.joinToString("/", prefix = "/")
    }

    private fun normalizePrefix(prefix: String): String =
        normalizeDisplayPath(prefix) ?: throw IllegalArgumentException("Invalid mount prefix: $prefix")

    private fun realPathOrNull(path: Path): Path? = try {
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) path.toRealPath() else null
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    private fun hasOwnerExecuteBit(path: Path): Boolean {
        if (POSIX_SUPPORTED) {
            return try {
                PosixFilePermission.OWNER_EXECUTE in Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS)
            } catch (_: IOException) {
                false
            } catch (_: UnsupportedOperationException) {
                false
            }
        }
        return path.toFile().canExecute()
    }

    private fun applyExecutableBit(path: Path, executable: Boolean) {
        if (POSIX_SUPPORTED) {
            try {
                val perms = Files.getPosixFilePermissions(path).toMutableSet()
                if (executable) {
                    perms.add(PosixFilePermission.OWNER_EXECUTE)
                } else {
                    perms.remove(PosixFilePermission.OWNER_EXECUTE)
                }
                Files.setPosixFilePermissions(path, perms)
            } catch (_: IOException) {
                // Best effort when filesystem reports posix view but rejects chmod.
            } catch (_: UnsupportedOperationException) {
                // Ignore on non-POSIX filesystems.
            }
        } else {
            path.toFile().setExecutable(executable, true)
        }
    }

    private fun deleteQuietly(path: Path) {
        try {
            Files.deleteIfExists(path)
        } catch (_: IOException) {
            // Best effort cleanup for temp files.
        } catch (_: SecurityException) {
            // Best effort cleanup for temp files.
        }
    }

    private fun mapIoException(e: IOException, message: String): FileOperationException {
        val failure = when {
            e is NoSuchFileException -> FileFailure.NotFound
            e is FileAlreadyExistsException -> FileFailure.AlreadyExists
            e is AccessDeniedException -> FileFailure.PermissionDenied
            e is DirectoryNotEmptyException -> FileFailure.PermissionDenied
            e is NotDirectoryException -> FileFailure.NotFound
            isNoSpaceException(e) -> FileFailure.NoSpace
            else -> FileFailure.Failed
        }
        return FileOperationException(failure, message, e)
    }

    private fun isNoSpaceException(e: Throwable): Boolean {
        var cur: Throwable? = e
        while (cur != null) {
            if (cur is ErrnoException) {
                val enospc = OsConstants.ENOSPC
                if (enospc != 0 && cur.errno == enospc) return true
            }
            val msg = cur.message
            if (msg != null && (msg.contains("ENOSPC", ignoreCase = true) || msg.contains("No space left on device", ignoreCase = true))) {
                return true
            }
            cur = cur.cause
        }
        return false
    }

    companion object {
        const val PHONE_STORAGE_ROOT = "/sdcard"
        const val TERMUX_FILES_ROOT = "/data/data/com.termux/files"
        private const val MAX_SYMLINK_DEPTH = 40
        private const val IO_BUFFER_SIZE = 64 * 1024
        private val POSIX_SUPPORTED =
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix")
    }
}

/** [LocalFileSystem] for the phone's shared storage under `/sdcard`. */
internal fun phoneStorageFileSystem(
    storageDir: File,
    busy: () -> Boolean = { false },
): LocalFileSystem = LocalFileSystem(
    mounts = mapOf(LocalFileSystem.PHONE_STORAGE_ROOT to storageDir),
    top = LocalFileSystem.PHONE_STORAGE_ROOT,
    startDirectory = { LocalFileSystem.PHONE_STORAGE_ROOT },
    guestSymlinkSemantics = false,
    protectedPaths = setOf(LocalFileSystem.PHONE_STORAGE_ROOT),
    busy = busy,
)

/** [LocalFileSystem] for a rootfs environment (PRoot, chroot-ng, or plugin runtime). */
internal fun rootfsFileSystem(
    filesDir: File,
    environment: LinuxEnvironment,
    fakeRoot: Boolean,
    busy: () -> Boolean = { false },
): LocalFileSystem = LocalFileSystem(
    mounts = mapOf("/" to environmentRootfsDir(filesDir, environment)),
    top = "/",
    startDirectory = {
        if (fakeRoot) {
            val rootEntry = stat("/root")
            if (rootEntry != null && (rootEntry.kind == FileKind.Directory || rootEntry.linkToDirectory)) {
                "/root"
            } else {
                "/"
            }
        } else {
            "/"
        }
    },
    guestSymlinkSemantics = true,
    protectedPaths = setOf("/"),
    busy = busy,
)

/** [LocalFileSystem] for a Termux environment with a virtual read-only `/data/data/com.termux/files` root. */
internal fun termuxFileSystem(
    filesDir: File,
    environment: LinuxEnvironment,
    busy: () -> Boolean = { false },
): LocalFileSystem = LocalFileSystem(
    mounts = mapOf(
        "${LocalFileSystem.TERMUX_FILES_ROOT}/home" to termuxHomeDir(filesDir, environment.id),
        "${LocalFileSystem.TERMUX_FILES_ROOT}/usr" to termuxPrefixDir(filesDir, environment.id),
    ),
    top = LocalFileSystem.TERMUX_FILES_ROOT,
    startDirectory = { "${LocalFileSystem.TERMUX_FILES_ROOT}/home" },
    // Termux's absolute links name its own prefix (/data/data/com.termux/files/usr/...), which
    // are this tree's display paths, not paths on the device.
    guestSymlinkSemantics = true,
    virtualDirectories = setOf(LocalFileSystem.TERMUX_FILES_ROOT),
    protectedPaths = setOf(
        LocalFileSystem.TERMUX_FILES_ROOT,
        "${LocalFileSystem.TERMUX_FILES_ROOT}/home",
        "${LocalFileSystem.TERMUX_FILES_ROOT}/usr",
    ),
    busy = busy,
)
