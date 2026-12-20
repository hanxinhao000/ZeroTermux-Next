package dev.zerotermux.files.data

import android.content.Context
import dev.zerotermux.files.FileEntry
import dev.zerotermux.files.FileFailure
import dev.zerotermux.files.FileKind
import dev.zerotermux.files.FileOperationException
import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.runtime.RuntimePaths
import dev.zerotermux.runtime.data.ChrootLaunch
import dev.zerotermux.runtime.data.findSuPath
import dev.zerotermux.runtime.data.runtimePaths
import dev.zerotermux.runtime.feedStdinScript
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.UUID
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
        val paths = requireSuPaths()
        val script = when (mode) {
            Mode.Phone -> SuScripts.listPhone(normalized)
            is Mode.Chroot -> SuScripts.listChroot(mode.rootfs, normalized)
        }
        val result = runner.run(ChrootLaunch.suScriptSpec(paths, script, mountMaster = true), DEFAULT_TIMEOUT_MS)
        ensureSuSuccess(result)
        return parseListOutput(normalized, result.stdout)
    }

    override suspend fun stat(path: String): FileEntry? {
        val normalized = normalizeOrThrow(path)
        val paths = requireSuPaths()
        val script = when (mode) {
            Mode.Phone -> SuScripts.statPhone(normalized)
            is Mode.Chroot -> SuScripts.statChroot(mode.rootfs, normalized)
        }
        val result = runner.run(ChrootLaunch.suScriptSpec(paths, script, mountMaster = true), DEFAULT_TIMEOUT_MS)
        ensureSuSuccess(result)
        return parseStatOutput(normalized, result.stdout)
    }

    override suspend fun makeDirectory(path: String) {
        checkNotBusy()
        val normalized = normalizeOrThrow(path)
        if (normalized == "/") {
            throw FileOperationException(FileFailure.AlreadyExists, "root already exists")
        }
        val paths = requireSuPaths()
        val script = when (mode) {
            Mode.Phone -> SuScripts.makeDirectoryPhone(normalized)
            is Mode.Chroot -> SuScripts.makeDirectoryChroot(mode.rootfs, normalized)
        }
        val result = runner.run(ChrootLaunch.suScriptSpec(paths, script, mountMaster = true), DEFAULT_TIMEOUT_MS)
        ensureSuSuccess(result)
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
        val paths = requireSuPaths()
        val hostSrc = resolveHostPathForGuard(paths, src)
        // Guard probe distinguishes an active mount under the source from other failures.
        val probeSpec = ChrootLaunch.unmountedSpec(paths, hostSrc, "exit 0")
        val probeResult = runner.run(probeSpec, DEFAULT_TIMEOUT_MS)
        checkMountGuardOutcome(probeResult)

        val renameScript = when (mode) {
            Mode.Phone -> SuScripts.renamePhone(src, dst)
            is Mode.Chroot -> SuScripts.renameChroot(mode.rootfs, src, dst)
        }
        val spec = ChrootLaunch.unmountedSpec(paths, hostSrc, renameScript)
        val result = runner.run(spec, DEFAULT_TIMEOUT_MS)
        ensureSuSuccess(result, mountGuardError = true)
    }

    override suspend fun delete(path: String, onRemoved: (String) -> Unit) {
        checkNotBusy()
        val normalized = normalizeOrThrow(path)
        if (normalized == "/") {
            throw FileOperationException(FileFailure.MountPoint, "cannot delete root")
        }
        val paths = requireSuPaths()
        val hostTarget = resolveHostPathForGuard(paths, normalized)
        val probeSpec = ChrootLaunch.unmountedSpec(paths, hostTarget, "exit 0")
        val probeResult = runner.run(probeSpec, DEFAULT_TIMEOUT_MS)
        checkMountGuardOutcome(probeResult)

        val deleteScript = SuScripts.deleteProtected(hostTarget)
        val deleteSpec = ChrootLaunch.unmountedSpec(paths, hostTarget, deleteScript)
        val result = runner.run(deleteSpec, DELETE_TIMEOUT_MS)
        ensureSuSuccess(result, mountGuardError = true)
        onRemoved(normalized.substringAfterLast('/'))
    }

    override suspend fun makeLink(path: String, target: String) {
        checkNotBusy()
        val normalized = normalizeOrThrow(path)
        if (normalized == "/") {
            throw FileOperationException(FileFailure.AlreadyExists, "cannot replace root with link")
        }
        val paths = requireSuPaths()
        val script = when (mode) {
            Mode.Phone -> SuScripts.makeLinkPhone(normalized, target)
            is Mode.Chroot -> SuScripts.makeLinkChroot(mode.rootfs, normalized, target)
        }
        val result = runner.run(ChrootLaunch.suScriptSpec(paths, script, mountMaster = true), DEFAULT_TIMEOUT_MS)
        ensureSuSuccess(result)
    }

    override suspend fun read(path: String, sink: suspend (ByteArray, Int) -> Unit): Long {
        val normalized = normalizeOrThrow(path)
        val paths = requireSuPaths()
        val script = when (mode) {
            Mode.Phone -> SuScripts.readPhone(normalized)
            is Mode.Chroot -> SuScripts.readChroot(mode.rootfs, normalized)
        }
        val result = runner.streamRead(
            ChrootLaunch.suScriptSpec(paths, script, mountMaster = true),
            STREAM_IDLE_TIMEOUT_MS,
            sink,
        )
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
        val paths = requireSuPaths()
        val token = UUID.randomUUID().toString().replace("-", "").take(16)
        val script = when (mode) {
            Mode.Phone -> SuScripts.writePhone(normalized, executable, token)
            is Mode.Chroot -> SuScripts.writeChroot(mode.rootfs, normalized, executable, token)
        }
        val cleanupScript = when (mode) {
            Mode.Phone -> SuScripts.cleanupWriteTempPhone(normalized, token)
            is Mode.Chroot -> SuScripts.cleanupWriteTempChroot(mode.rootfs, normalized, token)
        }
        try {
            val result = runner.streamWrite(
                ChrootLaunch.suScriptSpec(paths, script, mountMaster = true),
                STREAM_IDLE_TIMEOUT_MS,
                source,
            )
            ensureSuSuccess(result)
        } catch (c: CancellationException) {
            withContext(NonCancellable) {
                runner.run(ChrootLaunch.suScriptSpec(paths, cleanupScript, mountMaster = true), DEFAULT_TIMEOUT_MS)
            }
            throw c
        } catch (e: FileOperationException) {
            withContext(NonCancellable) {
                runner.run(ChrootLaunch.suScriptSpec(paths, cleanupScript, mountMaster = true), DEFAULT_TIMEOUT_MS)
            }
            throw e
        } catch (e: IOException) {
            withContext(NonCancellable) {
                runner.run(ChrootLaunch.suScriptSpec(paths, cleanupScript, mountMaster = true), DEFAULT_TIMEOUT_MS)
            }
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

    private suspend fun resolveHostPathForGuard(paths: RuntimePaths, normalizedGuest: String): String {
        return when (mode) {
            Mode.Phone -> normalizedGuest
            is Mode.Chroot -> {
                val script = SuScripts.resolveHostPathChroot(mode.rootfs, normalizedGuest)
                val result = runner.run(ChrootLaunch.suScriptSpec(paths, script, mountMaster = true), DEFAULT_TIMEOUT_MS)
                ensureSuSuccess(result)
                val resolved = result.stdout.toString(StandardCharsets.UTF_8).trimEnd('\n', '\u0000')
                if (!isInsideRootfs(mode.rootfs, resolved)) {
                    throw FileOperationException(FileFailure.NotFound, "path leaves rootfs")
                }
                resolved
            }
        }
    }

    private fun checkMountGuardOutcome(result: SuCommandResult) {
        if (!result.spawned || result.timedOut) {
            throw FileOperationException(FileFailure.PermissionDenied, result.spawnError ?: "su failed or timed out")
        }
        if (result.exitCode != 0) {
            if (isSuRejection(result.stderr)) {
                throw FileOperationException(FileFailure.PermissionDenied, "su denied")
            }
            throw FileOperationException(FileFailure.MountPoint, "mount point under target")
        }
    }

    private fun ensureSuSuccess(result: SuCommandResult, mountGuardError: Boolean = false) {
        if (!result.spawned || result.timedOut) {
            throw FileOperationException(FileFailure.PermissionDenied, result.spawnError ?: "su failed or timed out")
        }
        if (result.exitCode != 0) {
            if (mountGuardError && result.stderr.contains("Mounts remain under")) {
                throw FileOperationException(FileFailure.MountPoint, "mount point under target")
            }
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

        internal fun isInsideRootfs(rootfs: String, hostPath: String): Boolean =
            hostPath == rootfs || hostPath.startsWith("$rootfs/")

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

        internal fun isSuRejection(stderr: String): Boolean {
            val lower = stderr.lowercase()
            if (lower.isBlank()) return true
            return "not allowed to su" in lower ||
                "su:" in lower ||
                "permission denied" in lower && "stat:" !in lower && "rm:" !in lower &&
                "mv:" !in lower && "mkdir:" !in lower && "ln:" !in lower &&
                "cat:" !in lower && "cd:" !in lower && "chown:" !in lower && "chmod:" !in lower
        }

        internal fun mapFailure(exitCode: Int?, stderr: String): FileOperationException {
            val lower = stderr.lowercase()
            val failure = when {
                isSuRejection(stderr) && exitCode != 0 &&
                    "no such file" !in lower &&
                    "file exists" !in lower &&
                    "read-only file system" !in lower &&
                    "no space" !in lower -> FileFailure.PermissionDenied
                "no such file" in lower || "not a directory" in lower -> FileFailure.NotFound
                "file exists" in lower -> FileFailure.AlreadyExists
                "permission denied" in lower || "read-only file system" in lower -> FileFailure.PermissionDenied
                "no space" in lower -> FileFailure.NoSpace
                else -> FileFailure.Failed
            }
            return FileOperationException(failure, failure.name)
        }
    }
}

/**
 * Pure shell-script builders for [SuFileSystem]. All paths and names are single-quote escaped.
 */
internal object SuScripts {

    fun singleQuote(arg: String): String = "'" + arg.replace("'", "'\\''") + "'"

    /**
     * Resolves a guest path inside [rootfs] following container symlink semantics:
     * absolute symlink targets map back to [rootfs], and `..` never escapes `/`.
     * Sets `_RG_GUEST` and `_RG_HOST` without spawning subshells so trailing newlines
     * in link targets are preserved.
     */
    private const val RESOLVE_GUEST_FN = """
resolve_guest() {
  _rg_rootfs="$1"
  _rg_raw="$2"
  _rg_follow="$3"
  _rg_old_ifs="${'$'}IFS"
  case "$-" in
    *f*) _rg_noglob=1 ;;
    *) _rg_noglob=0 ;;
  esac
  set -f
  _rg_cur=""
  _rg_hops=0
  IFS=/
  set -- ${'$'}_rg_raw
  while [ "${'$'}#" -gt 0 ]; do
    _rg_seg="$1"
    shift
    case "${'$'}_rg_seg" in
      ""|".") continue ;;
      "..")
        if [ -n "${'$'}_rg_cur" ] && [ ! -d "${'$'}_rg_rootfs${'$'}_rg_cur" ]; then
          IFS="${'$'}_rg_old_ifs"; [ "${'$'}_rg_noglob" = 0 ] && set +f
          printf 'No such file or directory\n' >&2
          return 1
        fi
        _rg_cur="${'$'}{_rg_cur%/*}"
        continue ;;
    esac
    _rg_next="${'$'}_rg_cur/${'$'}_rg_seg"
    _rg_host="${'$'}_rg_rootfs${'$'}_rg_next"
    if [ "${'$'}#" -gt 0 ] || [ "${'$'}_rg_follow" = "1" ]; then
      if [ -L "${'$'}_rg_host" ]; then
        _rg_hops=$((_rg_hops + 1))
        if [ "${'$'}_rg_hops" -gt 40 ]; then
          IFS="${'$'}_rg_old_ifs"; [ "${'$'}_rg_noglob" = 0 ] && set +f
          printf 'Too many levels of symbolic links\n' >&2
          return 1
        fi
        _rg_tgt=$(readlink -- "${'$'}_rg_host" 2>/dev/null; printf x) || {
          IFS="${'$'}_rg_old_ifs"; [ "${'$'}_rg_noglob" = 0 ] && set +f
          printf 'No such file or directory\n' >&2
          return 1
        }
        _rg_tgt="${'$'}{_rg_tgt%?x}"
        if [ -z "${'$'}_rg_tgt" ]; then
          IFS="${'$'}_rg_old_ifs"; [ "${'$'}_rg_noglob" = 0 ] && set +f
          printf 'No such file or directory\n' >&2
          return 1
        fi
        case "${'$'}_rg_tgt" in
          /*) _rg_cur="" ;;
        esac
        IFS=/
        set -- ${'$'}_rg_tgt "$@"
        continue
      fi
    fi
    _rg_cur="${'$'}_rg_next"
  done
  [ -z "${'$'}_rg_cur" ] && _rg_cur="/"
  _RG_GUEST="${'$'}_rg_cur"
  if [ "${'$'}_rg_cur" = "/" ]; then
    _RG_HOST="${'$'}_rg_rootfs"
  else
    _RG_HOST="${'$'}_rg_rootfs${'$'}_rg_cur"
  fi
  IFS="${'$'}_rg_old_ifs"; [ "${'$'}_rg_noglob" = 0 ] && set +f
  return 0
}
"""

    fun listPhone(directory: String): String {
        val dirQ = singleQuote(directory)
        return """
            cd -- $dirQ || exit $?
            cat /proc/mounts || exit 1
            printf '\0'
            for f in * .*; do
              [ "${'$'}f" = . ] || [ "${'$'}f" = .. ] && continue
              [ -e "${'$'}f" ] || [ -L "${'$'}f" ] || continue
              meta=$(stat -c '%f|%s|%Y' -- "${'$'}f" 2>/dev/null) || continue
              printf '%s\0' "${'$'}meta"
              printf '%s\0' "${'$'}f"
              if [ -L "${'$'}f" ]; then
                readlink -z -- "${'$'}f" 2>/dev/null || printf '\0'
                [ -d "${'$'}f" ] && printf '1\0' || printf '0\0'
              fi
            done
        """.trimIndent() + "\n"
    }

    fun listChroot(rootfs: String, directory: String): String {
        val rootQ = singleQuote(rootfs)
        val dirQ = singleQuote(directory)
        return RESOLVE_GUEST_FN + """
            resolve_guest $rootQ $dirQ 1 || exit 1
            _list_guest="${'$'}_RG_GUEST"
            _list_host="${'$'}_RG_HOST"
            [ -d "${'$'}_list_host" ] || { printf 'Not a directory\n' >&2; exit 1; }
            cd -- "${'$'}_list_host" || exit $?
            cat /proc/mounts || exit 1
            printf '\0'
            for f in * .*; do
              [ "${'$'}f" = . ] || [ "${'$'}f" = .. ] && continue
              [ -e "${'$'}f" ] || [ -L "${'$'}f" ] || continue
              meta=$(stat -c '%f|%s|%Y' -- "${'$'}f" 2>/dev/null) || continue
              printf '%s\0' "${'$'}meta"
              printf '%s\0' "${'$'}f"
              if [ -L "${'$'}f" ]; then
                readlink -z -- "${'$'}f" 2>/dev/null || printf '\0'
                if [ "${'$'}_list_guest" = "/" ]; then
                  _child_guest="/${'$'}f"
                else
                  _child_guest="${'$'}_list_guest/${'$'}f"
                fi
                if resolve_guest $rootQ "${'$'}_child_guest" 1 2>/dev/null && [ -d "${'$'}_RG_HOST" ]; then
                  printf '1\0'
                else
                  printf '0\0'
                fi
              fi
            done
        """.trimIndent() + "\n"
    }

    fun statPhone(path: String): String {
        val pathQ = singleQuote(path)
        return """
            cat /proc/mounts || exit 1
            printf '\0'
            if [ ! -e $pathQ ] && [ ! -L $pathQ ]; then
              exit 0
            fi
            meta=$(stat -c '%f|%s|%Y' -- $pathQ) || exit $?
            printf '%s\0' "${'$'}meta"
            if [ -L $pathQ ]; then
              readlink -z -- $pathQ 2>/dev/null || printf '\0'
              [ -d $pathQ ] && printf '1\0' || printf '0\0'
            fi
        """.trimIndent() + "\n"
    }

    fun statChroot(rootfs: String, path: String): String {
        val rootQ = singleQuote(rootfs)
        val pathQ = singleQuote(path)
        return RESOLVE_GUEST_FN + """
            cat /proc/mounts || exit 1
            printf '\0'
            if ! resolve_guest $rootQ $pathQ 0 2>/dev/null; then
              exit 0
            fi
            _st_guest="${'$'}_RG_GUEST"
            _st_host="${'$'}_RG_HOST"
            if [ ! -e "${'$'}_st_host" ] && [ ! -L "${'$'}_st_host" ]; then
              exit 0
            fi
            meta=$(stat -c '%f|%s|%Y' -- "${'$'}_st_host") || exit $?
            printf '%s\0' "${'$'}meta"
            if [ -L "${'$'}_st_host" ]; then
              readlink -z -- "${'$'}_st_host" 2>/dev/null || printf '\0'
              if resolve_guest $rootQ "${'$'}_st_guest" 1 2>/dev/null && [ -d "${'$'}_RG_HOST" ]; then
                printf '1\0'
              else
                printf '0\0'
              fi
            fi
        """.trimIndent() + "\n"
    }

    fun resolveHostPathChroot(rootfs: String, path: String): String {
        val rootQ = singleQuote(rootfs)
        val pathQ = singleQuote(path)
        return RESOLVE_GUEST_FN + """
            resolve_guest $rootQ $pathQ 0 || exit 1
            printf '%s\n' "${'$'}_RG_HOST"
        """.trimIndent() + "\n"
    }

    fun makeDirectoryPhone(path: String): String {
        val pathQ = singleQuote(path)
        return "mkdir -- $pathQ\n"
    }

    fun makeDirectoryChroot(rootfs: String, path: String): String {
        val parent = parentPath(path)
        val name = path.substringAfterLast('/')
        val rootQ = singleQuote(rootfs)
        val parentQ = singleQuote(parent)
        val nameQ = singleQuote(name)
        return RESOLVE_GUEST_FN + """
            resolve_guest $rootQ $parentQ 1 || exit 1
            [ -d "${'$'}_RG_HOST" ] || { printf 'No such file or directory\n' >&2; exit 1; }
            mkdir -- "${'$'}_RG_HOST"/$nameQ
        """.trimIndent() + "\n"
    }

    fun renamePhone(src: String, dst: String): String {
        val srcQ = singleQuote(src)
        val dstQ = singleQuote(dst)
        return """
            [ -e $srcQ ] || [ -L $srcQ ] || { printf 'No such file or directory\n' >&2; exit 1; }
            if [ -e $dstQ ] || [ -L $dstQ ]; then
              printf 'File exists\n' >&2
              exit 1
            fi
            mv -- $srcQ $dstQ
        """.trimIndent()
    }

    fun renameChroot(rootfs: String, src: String, dst: String): String {
        val srcParent = parentPath(src)
        val srcName = src.substringAfterLast('/')
        val dstParent = parentPath(dst)
        val dstName = dst.substringAfterLast('/')
        val rootQ = singleQuote(rootfs)
        return RESOLVE_GUEST_FN + """
            resolve_guest $rootQ ${singleQuote(srcParent)} 1 || exit 1
            _src_dir="${'$'}_RG_HOST"
            [ -d "${'$'}_src_dir" ] || { printf 'No such file or directory\n' >&2; exit 1; }
            _src="${'$'}_src_dir"/${singleQuote(srcName)}
            [ -e "${'$'}_src" ] || [ -L "${'$'}_src" ] || { printf 'No such file or directory\n' >&2; exit 1; }
            resolve_guest $rootQ ${singleQuote(dstParent)} 1 || exit 1
            _dst_dir="${'$'}_RG_HOST"
            [ -d "${'$'}_dst_dir" ] || { printf 'No such file or directory\n' >&2; exit 1; }
            _dst="${'$'}_dst_dir"/${singleQuote(dstName)}
            if [ -e "${'$'}_dst" ] || [ -L "${'$'}_dst" ]; then
              printf 'File exists\n' >&2
              exit 1
            fi
            mv -- "${'$'}_src" "${'$'}_dst"
        """.trimIndent()
    }

    fun deleteProtected(hostTarget: String): String {
        val targetQ = singleQuote(hostTarget)
        return """
            [ -e $targetQ ] || [ -L $targetQ ] || { printf 'No such file or directory\n' >&2; exit 1; }
            rm -rf -- $targetQ || exit $?
            if [ -e $targetQ ] || [ -L $targetQ ]; then
              printf 'Permission denied\n' >&2
              exit 1
            fi
        """.trimIndent()
    }

    fun makeLinkPhone(path: String, target: String): String =
        "ln -s -- ${singleQuote(target)} ${singleQuote(path)}\n"

    fun makeLinkChroot(rootfs: String, path: String, target: String): String {
        val parent = parentPath(path)
        val name = path.substringAfterLast('/')
        return RESOLVE_GUEST_FN + """
            resolve_guest ${singleQuote(rootfs)} ${singleQuote(parent)} 1 || exit 1
            [ -d "${'$'}_RG_HOST" ] || { printf 'No such file or directory\n' >&2; exit 1; }
            ln -s -- ${singleQuote(target)} "${'$'}_RG_HOST"/${singleQuote(name)}
        """.trimIndent() + "\n"
    }

    fun readPhone(path: String): String {
        val pathQ = singleQuote(path)
        return """
            [ -e $pathQ ] || { printf 'No such file or directory\n' >&2; exit 1; }
            [ ! -d $pathQ ] || { printf 'Is a directory\n' >&2; exit 1; }
            exec cat -- $pathQ
        """.trimIndent() + "\n"
    }

    fun readChroot(rootfs: String, path: String): String =
        RESOLVE_GUEST_FN + """
            resolve_guest ${singleQuote(rootfs)} ${singleQuote(path)} 1 || exit 1
            [ -e "${'$'}_RG_HOST" ] || { printf 'No such file or directory\n' >&2; exit 1; }
            [ ! -d "${'$'}_RG_HOST" ] || { printf 'Is a directory\n' >&2; exit 1; }
            exec cat -- "${'$'}_RG_HOST"
        """.trimIndent() + "\n"

    fun writePhone(path: String, executable: Boolean, token: String): String {
        val parent = parentPath(path)
        val name = path.substringAfterLast('/')
        val parentQ = singleQuote(parent)
        val targetQ = singleQuote(path)
        val tmpQ = singleQuote(if (parent == "/") "/.zt-tmp-$token" else "$parent/.zt-tmp-$token")
        val chmodFlag = if (executable) "u+x" else "u-x"
        // Wrapped in { ...; } so sh parses the entire script block before emitting READY,
        // ensuring sh's stdin buffer is empty when binary payload bytes arrive for cat.
        return """
            {
              [ -d $parentQ ] || { printf 'No such file or directory\n' >&2; exit 1; }
              [ ! -d $targetQ ] || { printf 'Is a directory\n' >&2; exit 1; }
              : > $tmpQ || exit $?
              printf 'READY\n'
              if ! cat > $tmpQ; then
                rm -f -- $tmpQ
                exit 1
              fi
              _owner=$(stat -c '%u:%g' -- $parentQ 2>/dev/null)
              if [ -n "${'$'}_owner" ]; then
                chown "${'$'}_owner" -- $tmpQ 2>/dev/null || true
              fi
              chmod $chmodFlag -- $tmpQ || { rm -f -- $tmpQ; exit 1; }
              mv -f -- $tmpQ $targetQ || { rm -f -- $tmpQ; exit 1; }
            }
        """.trimIndent() + "\n"
    }

    fun writeChroot(rootfs: String, path: String, executable: Boolean, token: String): String {
        val parent = parentPath(path)
        val name = path.substringAfterLast('/')
        val rootQ = singleQuote(rootfs)
        val parentQ = singleQuote(parent)
        val nameQ = singleQuote(name)
        val chmodFlag = if (executable) "u+x" else "u-x"
        return "{\n" + RESOLVE_GUEST_FN + """
              resolve_guest $rootQ $parentQ 1 || exit 1
              _w_dir="${'$'}_RG_HOST"
              [ -d "${'$'}_w_dir" ] || { printf 'No such file or directory\n' >&2; exit 1; }
              _w_target="${'$'}_w_dir"/$nameQ
              [ ! -d "${'$'}_w_target" ] || { printf 'Is a directory\n' >&2; exit 1; }
              _w_tmp="${'$'}_w_dir/.zt-tmp-$token"
              : > "${'$'}_w_tmp" || exit $?
              printf 'READY\n'
              if ! cat > "${'$'}_w_tmp"; then
                rm -f -- "${'$'}_w_tmp"
                exit 1
              fi
              chown 0:0 -- "${'$'}_w_tmp" || { rm -f -- "${'$'}_w_tmp"; exit 1; }
              chmod $chmodFlag -- "${'$'}_w_tmp" || { rm -f -- "${'$'}_w_tmp"; exit 1; }
              mv -f -- "${'$'}_w_tmp" "${'$'}_w_target" || { rm -f -- "${'$'}_w_tmp"; exit 1; }
            }
        """.trimIndent() + "\n"
    }

    fun cleanupWriteTempPhone(path: String, token: String): String {
        val parent = parentPath(path)
        val tmp = if (parent == "/") "/.zt-tmp-$token" else "$parent/.zt-tmp-$token"
        return "rm -f -- ${singleQuote(tmp)}\n"
    }

    fun cleanupWriteTempChroot(rootfs: String, path: String, token: String): String {
        val parent = parentPath(path)
        return RESOLVE_GUEST_FN + """
            resolve_guest ${singleQuote(rootfs)} ${singleQuote(parent)} 1 2>/dev/null || exit 0
            rm -f -- "${'$'}_RG_HOST/.zt-tmp-$token"
        """.trimIndent() + "\n"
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
                    source { buf, len ->
                        if (len > 0) {
                            stdin.write(buf, 0, len)
                        }
                    }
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
