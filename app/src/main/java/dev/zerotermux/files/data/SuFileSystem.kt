package dev.zerotermux.files.data

import android.content.Context
import dev.zerotermux.files.FileEntry
import dev.zerotermux.files.FileFailure
import dev.zerotermux.files.FileKind
import dev.zerotermux.files.FileOperationException
import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.runtime.RuntimePaths
import dev.zerotermux.runtime.ZtRootError
import dev.zerotermux.runtime.data.ChrootLaunch
import dev.zerotermux.runtime.data.ZtRoot
import dev.zerotermux.runtime.data.findSuPath
import dev.zerotermux.runtime.data.runtimePaths
import dev.zerotermux.runtime.feedStdinScript
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/**
 * Result of running a non-streaming su shell script.
 */
internal data class SuCommandResult(
    val spawned: Boolean,
    val timedOut: Boolean,
    val exitCode: Int?,
    val stdout: ByteArray,
    val stderr: String,
    val spawnError: String? = null,
)

/**
 * Executes [LaunchSpec] su scripts; extracted so unit tests can verify scripts and output parsing
 * without spawning a real su binary.
 */
internal interface SuCommandRunner {
    suspend fun run(spec: LaunchSpec, timeoutMs: Long): SuCommandResult

    suspend fun streamRead(
        spec: LaunchSpec,
        idleTimeoutMs: Long,
        sink: suspend (ByteArray, Int) -> Unit,
    ): SuReadResult

    suspend fun streamWrite(
        spec: LaunchSpec,
        timeoutMs: Long,
        source: suspend (suspend (ByteArray, Int) -> Unit) -> Unit,
    ): SuCommandResult
}

internal data class SuReadResult(
    val spawned: Boolean,
    val timedOut: Boolean,
    val exitCode: Int?,
    val bytesRead: Long,
    val stderr: String,
    val spawnError: String? = null,
)

/**
 * [FileSystem] backed by `su --mount-master`.
 *
 * Two modes exist:
 * - [phone]: browses the device's whole filesystem from `"/"`, opening at `"/sdcard"`.
 * - [chroot]: browses a ruri chroot environment's rootfs where `"/"` maps to the rootfs
 *   directory on the host and symbolic links are resolved under container semantics.
 */
internal class SuFileSystem private constructor(
    private val mode: Mode,
    private val pathsProvider: () -> RuntimePaths,
    private val runner: SuCommandRunner,
    private val busy: () -> Boolean,
) : FileSystem {

    private sealed interface Mode {
        data object Phone : Mode
        data class Chroot(val rootfs: String) : Mode
    }

    override val top: String = "/"

    override suspend fun start(): String = when (mode) {
        Mode.Phone -> "/sdcard"
        is Mode.Chroot -> {
            val rootEntry = stat("/root")
            val isDir = rootEntry != null &&
                (rootEntry.kind == FileKind.Directory || (rootEntry.kind == FileKind.Link && rootEntry.linkToDirectory))
            if (isDir) "/root" else "/"
        }
    }

    override suspend fun list(directory: String): List<FileEntry> {
        val normalized = normalizeOrThrow(directory)
        val result = runner.run(rootSpec("ls", normalized), DEFAULT_TIMEOUT_MS)
        ensureSuSuccess(result)
        return parseListOutput(normalized, result.stdout)
    }

    override suspend fun stat(path: String): FileEntry? {
        val normalized = normalizeOrThrow(path)
        val result = runner.run(rootSpec("stat", normalized), DEFAULT_TIMEOUT_MS)
        ensureSuSuccess(result)
        return parseStatOutput(normalized, result.stdout)
    }

    override suspend fun makeDirectory(path: String) {
        checkNotBusy()
        val normalized = normalizeOrThrow(path)
        if (normalized == "/") {
            throw FileOperationException(FileFailure.AlreadyExists, "root already exists")
        }
        ensureSuSuccess(runner.run(rootSpec("mkdir", normalized), DEFAULT_TIMEOUT_MS))
    }

    override suspend fun rename(path: String, target: String) {
        checkNotBusy()
        val src = normalizeOrThrow(path)
        val dst = normalizeOrThrow(target)
        if (src == "/") {
            throw FileOperationException(FileFailure.MountPoint, "cannot rename root")
        }
        if (dst == "/") {
            throw FileOperationException(FileFailure.AlreadyExists, "target is root")
        }
        // The program checks for mounts at or under the source in its own mount namespace
        // before it moves anything, so the verdict and the move are one process.
        ensureSuSuccess(runner.run(rootSpec("rename", "--guard-source", src, dst), DEFAULT_TIMEOUT_MS))
    }

    override suspend fun delete(path: String, onRemoved: (String) -> Unit) {
        checkNotBusy()
        val normalized = normalizeOrThrow(path)
        if (normalized == "/") {
            throw FileOperationException(FileFailure.MountPoint, "cannot delete root")
        }
        val paths = requireSuPaths()
        // The device path is resolved by its own call because rm-tree takes real paths;
        // --exist makes a missing target an error instead of a silent success.
        val resolved = runner.run(rootSpec("resolve", "--exist", normalized), DEFAULT_TIMEOUT_MS)
        ensureSuSuccess(resolved)
        val hostTarget = resolved.stdout.toString(StandardCharsets.UTF_8).trimEnd('\u0000')
        val deleteSpec = ZtRoot.spec(
            paths,
            ZtRoot.Command("rm-tree", listOf(hostTarget), guards = listOf(hostTarget)),
        ) ?: throw FileOperationException(FileFailure.PermissionDenied, "su not found")
        ensureSuSuccess(runner.run(deleteSpec, DELETE_TIMEOUT_MS))
        onRemoved(normalized.substringAfterLast('/'))
    }

    override suspend fun makeLink(path: String, target: String) {
        checkNotBusy()
        val normalized = normalizeOrThrow(path)
        if (normalized == "/") {
            throw FileOperationException(FileFailure.AlreadyExists, "cannot replace root with link")
        }
        ensureSuSuccess(runner.run(rootSpec("symlink", target, normalized), DEFAULT_TIMEOUT_MS))
    }

    override suspend fun read(path: String, sink: suspend (ByteArray, Int) -> Unit): Long {
        val normalized = normalizeOrThrow(path)
        val result = runner.streamRead(rootSpec("read", normalized), STREAM_IDLE_TIMEOUT_MS, sink)
        if (!result.spawned || result.timedOut) {
            throw FileOperationException(FileFailure.PermissionDenied, result.spawnError ?: "su failed or timed out")
        }
        if (result.exitCode != 0) {
            throw mapFailure(result.exitCode, result.stderr)
        }
        return result.bytesRead
    }

    override suspend fun write(
        path: String,
        executable: Boolean,
        source: suspend (suspend (ByteArray, Int) -> Unit) -> Unit,
    ) {
        checkNotBusy()
        val normalized = normalizeOrThrow(path)
        if (normalized == "/") {
            throw FileOperationException(FileFailure.Failed, "cannot write root")
        }
        val options = if (executable) arrayOf("--exec") else emptyArray()
        try {
            // The program removes its temporary file itself when the framed input ends
            // early, so a cancelled upload needs no cleanup call from here.
            val result = runner.streamWrite(rootSpec("write", *options, normalized), STREAM_IDLE_TIMEOUT_MS, source)
            ensureSuSuccess(result)
        } catch (e: IOException) {
            throw FileOperationException(FileFailure.Failed, e.message ?: "write failed", e)
        }
    }

    private fun checkNotBusy() {
        if (busy()) {
            throw FileOperationException(FileFailure.Busy, "environment is busy")
        }
    }

    private fun requireSuPaths(): RuntimePaths {
        val paths = pathsProvider()
        if (paths.suPath.isNullOrEmpty()) {
            throw FileOperationException(FileFailure.PermissionDenied, "su not found")
        }
        return paths
    }

    /** su running `libztroot.so <command> [--root rootfs] <arguments>`, in the mount-master namespace. */
    private fun rootSpec(command: String, vararg arguments: String): LaunchSpec {
        val paths = requireSuPaths()
        val rootArguments = when (mode) {
            Mode.Phone -> emptyList()
            is Mode.Chroot -> listOf("--root", mode.rootfs)
        }
        return ZtRoot.spec(paths, ZtRoot.Command(command, rootArguments + arguments))
            ?: throw FileOperationException(FileFailure.PermissionDenied, "su not found")
    }

    private fun ensureSuSuccess(result: SuCommandResult) {
        if (!result.spawned || result.timedOut) {
            throw FileOperationException(FileFailure.PermissionDenied, result.spawnError ?: "su failed or timed out")
        }
        if (result.exitCode != 0) {
            throw mapFailure(result.exitCode, result.stderr)
        }
    }

    private fun parseListOutput(directory: String, stdout: ByteArray): List<FileEntry> {
        val tokens = splitNulTokens(stdout)
        if (tokens.isEmpty()) return emptyList()
        val mountsText = tokens[0].toString(StandardCharsets.UTF_8)
        val mountMatcher = buildMountMatcher(mountsText)
        val entries = ArrayList<FileEntry>()
        var idx = 1
        while (idx + 1 < tokens.size) {
            val meta = tokens[idx++].toString(StandardCharsets.UTF_8)
            val name = tokens[idx++].toString(StandardCharsets.UTF_8)
            val parsedMeta = parseStatMeta(meta) ?: continue
            var linkTarget: String? = null
            var linkToDirectory = false
            if (parsedMeta.kind == FileKind.Link) {
                if (idx + 1 >= tokens.size) break
                linkTarget = tokens[idx++].toString(StandardCharsets.UTF_8)
                val isDirFlag = tokens[idx++].toString(StandardCharsets.UTF_8)
                linkToDirectory = isDirFlag == "1"
            }
            val entryPath = childPath(directory, name)
            entries += FileEntry(
                name = name,
                path = entryPath,
                kind = parsedMeta.kind,
                sizeBytes = if (parsedMeta.kind == FileKind.File) parsedMeta.sizeBytes else null,
                modifiedAt = parsedMeta.modifiedAtMs,
                linkTarget = linkTarget,
                linkToDirectory = linkToDirectory,
                mountPoint = mountMatcher(entryPath),
            )
        }
        return entries
    }

    private fun parseStatOutput(path: String, stdout: ByteArray): FileEntry? {
        val tokens = splitNulTokens(stdout)
        if (tokens.size < 2) return null
        val mountsText = tokens[0].toString(StandardCharsets.UTF_8)
        val mountMatcher = buildMountMatcher(mountsText)
        val meta = tokens[1].toString(StandardCharsets.UTF_8)
        val parsedMeta = parseStatMeta(meta) ?: return null
        var linkTarget: String? = null
        var linkToDirectory = false
        if (parsedMeta.kind == FileKind.Link && tokens.size >= 4) {
            linkTarget = tokens[2].toString(StandardCharsets.UTF_8)
            linkToDirectory = tokens[3].toString(StandardCharsets.UTF_8) == "1"
        }
        val name = if (path == "/") "/" else path.substringAfterLast('/')
        return FileEntry(
            name = name,
            path = path,
            kind = parsedMeta.kind,
            sizeBytes = if (parsedMeta.kind == FileKind.File) parsedMeta.sizeBytes else null,
            modifiedAt = parsedMeta.modifiedAtMs,
            linkTarget = linkTarget,
            linkToDirectory = linkToDirectory,
            mountPoint = mountMatcher(path),
        )
    }

    private fun buildMountMatcher(mountsText: String): (String) -> Boolean {
        val mounts = when (mode) {
            Mode.Phone -> ChrootLaunch.parseMountPoints(mountsText).toSet()
            is Mode.Chroot -> ChrootLaunch.mountRelativePaths(mode.rootfs, mountsText)
        }
        return { displayPath -> displayPath in mounts }
    }

    companion object {
        private const val DEFAULT_TIMEOUT_MS = 15_000L
        private const val DELETE_TIMEOUT_MS = 60_000L
        private const val STREAM_IDLE_TIMEOUT_MS = 30_000L

        fun phone(
            context: Context,
            runner: SuCommandRunner = ProcessSuCommandRunner,
        ): SuFileSystem {
            val app = context.applicationContext
            return phone(
                pathsProvider = { runtimePaths(app).copy(suPath = findSuPath()) },
                runner = runner,
            )
        }

        fun phone(
            pathsProvider: () -> RuntimePaths,
            runner: SuCommandRunner = ProcessSuCommandRunner,
        ): SuFileSystem = SuFileSystem(
            mode = Mode.Phone,
            pathsProvider = pathsProvider,
            runner = runner,
            busy = { false },
        )

        fun chroot(
            context: Context,
            rootfs: String,
            busy: () -> Boolean,
            runner: SuCommandRunner = ProcessSuCommandRunner,
        ): SuFileSystem {
            val app = context.applicationContext
            return chroot(
                rootfs = rootfs,
                busy = busy,
                pathsProvider = { runtimePaths(app).copy(suPath = findSuPath()) },
                runner = runner,
            )
        }

        fun chroot(
            rootfs: String,
            busy: () -> Boolean,
            pathsProvider: () -> RuntimePaths,
            runner: SuCommandRunner = ProcessSuCommandRunner,
        ): SuFileSystem {
            val normalizedRootfs = normalizeDisplayPath(rootfs)
            require(normalizedRootfs != "/") { "chroot rootfs must not be /" }
            val canonicalRootfs = try {
                File(normalizedRootfs).canonicalPath
            } catch (_: IOException) {
                normalizedRootfs
            }
            return SuFileSystem(
                mode = Mode.Chroot(canonicalRootfs),
                pathsProvider = pathsProvider,
                runner = runner,
                busy = busy,
            )
        }

        internal fun normalizeDisplayPath(path: String): String {
            if (!path.startsWith("/") || '\u0000' in path) {
                throw FileOperationException(FileFailure.NotFound, "invalid path")
            }
            val stack = ArrayList<String>()
            for (segment in path.split('/')) {
                when (segment) {
                    "", "." -> Unit
                    ".." -> if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex)
                    else -> stack += segment
                }
            }
            return if (stack.isEmpty()) "/" else "/" + stack.joinToString("/")
        }

        private fun normalizeOrThrow(path: String): String = normalizeDisplayPath(path)

        internal fun splitNulTokens(bytes: ByteArray): List<ByteArray> {
            if (bytes.isEmpty()) return emptyList()
            val out = ArrayList<ByteArray>()
            var start = 0
            for (i in bytes.indices) {
                if (bytes[i] == 0.toByte()) {
                    out += bytes.copyOfRange(start, i)
                    start = i + 1
                }
            }
            if (start < bytes.size) {
                out += bytes.copyOfRange(start, bytes.size)
            }
            return out
        }

        internal data class StatMeta(
            val kind: FileKind,
            val sizeBytes: Long?,
            val modifiedAtMs: Long?,
        )

        internal fun parseStatMeta(meta: String): StatMeta? {
            val parts = meta.split('|')
            if (parts.size < 3) return null
            val modeHex = parts[0].trim().toIntOrNull(16) ?: return null
            val size = parts[1].trim().toLongOrNull()
            val mtimeSec = parts[2].trim().toLongOrNull()
            val kind = when (modeHex and 0xf000) {
                0x4000 -> FileKind.Directory
                0x8000 -> FileKind.File
                0xa000 -> FileKind.Link
                else -> FileKind.Other
            }
            return StatMeta(
                kind = kind,
                sizeBytes = size,
                modifiedAtMs = mtimeSec?.takeIf { it > 0 }?.times(1000L),
            )
        }

        /**
         * The failure for a non-zero exit of the program: its own error line says what
         * happened; without one su refused the program or never ran it, and a usage error
         * (status 2) is a bug in the caller.
         */
        internal fun mapFailure(exitCode: Int?, stderr: String): FileOperationException {
            val error = ZtRootError.parse(stderr)
                ?: return if (exitCode == 2) {
                    FileOperationException(FileFailure.Failed, "usage")
                } else {
                    FileOperationException(FileFailure.PermissionDenied, "su refused the program")
                }
            val failure = when {
                error.mountsRemain -> FileFailure.MountPoint
                error.errno == "ENOENT" || error.errno == "ENOTDIR" -> FileFailure.NotFound
                error.errno == "EEXIST" -> FileFailure.AlreadyExists
                error.errno == "EACCES" || error.errno == "EPERM" || error.errno == "EROFS" -> FileFailure.PermissionDenied
                error.errno == "ENOSPC" || error.errno == "EDQUOT" -> FileFailure.NoSpace
                else -> FileFailure.Failed
            }
            return FileOperationException(failure, "${error.errno} at ${error.step}")
        }
    }
}

/**
 * Default [SuCommandRunner] spawning real `su` processes via [ProcessBuilder].
 */
internal object ProcessSuCommandRunner : SuCommandRunner {
    private const val IO_BUFFER_SIZE = 16 * 1024
    private const val MAX_STDERR_BYTES = 64 * 1024

    override suspend fun run(spec: LaunchSpec, timeoutMs: Long): SuCommandResult =
        withContext(Dispatchers.IO) {
            val process = startProcess(spec)
                ?: return@withContext SuCommandResult(false, false, null, ByteArray(0), "", "failed to start su")
            try {
                process.feedStdinScript(spec)
                val stdoutBuf = ByteArrayOutputStream()
                val stderrBuf = ByteArrayOutputStream()
                val outThread = Thread {
                    try {
                        process.inputStream.copyTo(stdoutBuf, IO_BUFFER_SIZE)
                    } catch (_: IOException) {
                    }
                }
                val errThread = Thread {
                    readLimited(process.errorStream, stderrBuf, MAX_STDERR_BYTES)
                }
                outThread.start()
                errThread.start()
                val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
                if (!finished) {
                    process.destroyForcibly()
                    process.waitFor(5, TimeUnit.SECONDS)
                }
                outThread.join(2_000)
                errThread.join(2_000)
                SuCommandResult(
                    spawned = true,
                    timedOut = !finished,
                    exitCode = if (finished) process.exitValue() else null,
                    stdout = stdoutBuf.toByteArray(),
                    stderr = stderrBuf.toString(StandardCharsets.UTF_8.name()),
                )
            } finally {
                if (process.isAlive) {
                    process.destroyForcibly()
                }
            }
        }

    override suspend fun streamRead(
        spec: LaunchSpec,
        idleTimeoutMs: Long,
        sink: suspend (ByteArray, Int) -> Unit,
    ): SuReadResult = withContext(Dispatchers.IO) {
        val process = startProcess(spec)
            ?: return@withContext SuReadResult(false, false, null, 0L, "", "failed to start su")
        val stderrBuf = ByteArrayOutputStream()
        val errThread = Thread {
            readLimited(process.errorStream, stderrBuf, MAX_STDERR_BYTES)
        }
        errThread.start()
        try {
            process.feedStdinScript(spec)
            val buffer = ByteArray(IO_BUFFER_SIZE)
            var total = 0L
            val input = process.inputStream
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read > 0) {
                    total += read
                    sink(buffer, read)
                }
            }
            val finished = process.waitFor(idleTimeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                process.waitFor(5, TimeUnit.SECONDS)
            }
            errThread.join(2_000)
            SuReadResult(
                spawned = true,
                timedOut = !finished,
                exitCode = if (finished) process.exitValue() else null,
                bytesRead = total,
                stderr = stderrBuf.toString(StandardCharsets.UTF_8.name()),
            )
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
            }
        }
    }

    override suspend fun streamWrite(
        spec: LaunchSpec,
        timeoutMs: Long,
        source: suspend (suspend (ByteArray, Int) -> Unit) -> Unit,
    ): SuCommandResult = withContext(Dispatchers.IO) {
        val process = startProcess(spec)
            ?: return@withContext SuCommandResult(false, false, null, ByteArray(0), "", "failed to start su")
        val stderrBuf = ByteArrayOutputStream()
        val errThread = Thread {
            readLimited(process.errorStream, stderrBuf, MAX_STDERR_BYTES)
        }
        errThread.start()
        try {
            val script = spec.stdinScript ?: ""
            val stdin = process.outputStream
            try {
                stdin.write(script.toByteArray(StandardCharsets.UTF_8))
                stdin.flush()
            } catch (_: IOException) {
                // Process exited before reading the script; wait below reports the exit code/stderr.
            }
            val ready = readLineFromStream(process.inputStream)
            if (ready == "READY") {
                try {
                    // The program takes length-prefixed chunks and commits only after the
                    // empty one, so an upload that dies half way never replaces the file.
                    source { buf, len ->
                        if (len > 0) {
                            stdin.write(frameHeader(len))
                            stdin.write(buf, 0, len)
                        }
                    }
                    stdin.write(frameHeader(0))
                    stdin.flush()
                } finally {
                    try {
                        stdin.close()
                    } catch (_: IOException) {
                    }
                }
            } else {
                try {
                    stdin.close()
                } catch (_: IOException) {
                }
            }
            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                process.waitFor(5, TimeUnit.SECONDS)
            }
            errThread.join(2_000)
            SuCommandResult(
                spawned = true,
                timedOut = !finished,
                exitCode = if (finished) process.exitValue() else null,
                stdout = ByteArray(0),
                stderr = stderrBuf.toString(StandardCharsets.UTF_8.name()),
            )
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
            }
        }
    }

    private fun frameHeader(length: Int): ByteArray =
        byteArrayOf((length ushr 24).toByte(), (length ushr 16).toByte(), (length ushr 8).toByte(), length.toByte())

    internal fun startProcess(spec: LaunchSpec): Process? = try {
        ProcessBuilder(listOf(spec.executable) + spec.arguments).apply {
            environment().clear()
            environment().putAll(spec.environment)
            directory(File(spec.workingDirectory))
            redirectErrorStream(false)
        }.start()
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    private fun readLimited(stream: java.io.InputStream, out: ByteArrayOutputStream, limit: Int) {
        val buf = ByteArray(2048)
        var total = 0
        try {
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                val keep = minOf(n, limit - total)
                if (keep > 0) {
                    out.write(buf, 0, keep)
                    total += keep
                }
            }
        } catch (_: IOException) {
        }
    }

    private fun readLineFromStream(stream: java.io.InputStream): String? {
        val out = ByteArrayOutputStream()
        try {
            while (true) {
                val b = stream.read()
                if (b < 0) {
                    return if (out.size() == 0) null else out.toString(StandardCharsets.UTF_8.name())
                }
                if (b == '\n'.code) {
                    return out.toString(StandardCharsets.UTF_8.name()).trimEnd('\r')
                }
                out.write(b)
            }
        } catch (_: IOException) {
            return null
        }
    }
}
