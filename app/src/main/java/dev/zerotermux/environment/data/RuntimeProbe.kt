package dev.zerotermux.environment.data

import android.content.Context
import android.util.Log
import dev.zerotermux.environment.SuDiagnostics
import dev.zerotermux.environment.SuStep
import dev.zerotermux.environment.suFailureKind
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeChecks
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeSupport
import dev.zerotermux.environment.suOutputHead
import dev.zerotermux.runtime.ElfArchitecture
import dev.zerotermux.runtime.data.elfArchitecture
import dev.zerotermux.runtime.data.findSuPath
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Where the chroot runtime stands on this device, independent of any single environment.
 * [Failed] is the ask itself erroring — distinct from [Refused], which is su answering no.
 * [ManagerGrantRequired] means su is absent on PATH, but a known root manager is installed.
 */
internal sealed interface RootAccess {
    data object Unasked : RootAccess
    data object Checking : RootAccess
    data object Allowed : RootAccess
    data object Refused : RootAccess
    data object Failed : RootAccess
    data class ManagerGrantRequired(val managerName: String) : RootAccess
}

/**
 * The su request as a state machine, kept free of Android so unit tests can drive it with a
 * fake request. Every [request] runs one fresh check: a grant is remembered only as the current
 * state, never as a permanent verdict, so a revoked grant fails the next request.
 */
internal class RootAccessController(
    /** False on devices without the ruri engine. */
    private val askable: Boolean,
) {
    private val _state = MutableStateFlow<RootAccess>(RootAccess.Unasked)
    val state: StateFlow<RootAccess> = _state.asStateFlow()
    private val mutex = Mutex()

    /** Asks for root now; concurrent callers serialize, each getting a fresh answer. */
    suspend fun request(ask: suspend () -> RootAccess): RootAccess {
        if (!askable) return RootAccess.Unasked
        return mutex.withLock {
            val previous = _state.value
            _state.value = RootAccess.Checking
            _state.value = try {
                ask()
            } catch (cancelled: CancellationException) {
                // No verdict was reached; the last known state is the honest one.
                _state.value = previous
                throw cancelled
            } catch (failure: Exception) {
                _state.value = RootAccess.Failed
                throw failure
            }
            _state.value
        }
    }
}

/**
 * The real runtime checks, replacing [MockRuntimeProbe] while mock data is off.
 *
 * - chroot-ng: the packaged `libchrootng.so --probe` reports kernel, seccomp-filter and execmem
 *   support; it only exists for arm64, so its absence already means DeviceUnsupported. This probe
 *   runs once at startup because it never needs root.
 * - chroot (ruri): the packaged `libruri.so` must exist and su must resolve on the app's PATH —
 *   the same resolution [dev.zerotermux.runtime.data.runtimePaths] uses for launches, so a
 *   Magisk su outside the default PATH is found the same way. su itself is never executed here:
 *   root is requested only when [requestRoot] runs, which the UI calls when chroot is picked and
 *   the backend calls when a chroot environment starts. Until then the option reads Unasked, a
 *   denial reads RootRefused, and both stay tappable so asking again is always possible.
 * - Nothing is assumed: before the chroot-ng probe finishes the option reads Checking, and a
 *   rootfs whose binaries cannot be read reports EnvironmentUnsupported instead of passing.
 */
internal class RuntimeProbe(context: Context) {

    private val app = context.applicationContext
    private val nativeLibraryDir = app.applicationInfo.nativeLibraryDir
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * File checks only — no process is spawned, so this is safe to run during construction.
     * su presence is deliberately not part of this: KernelSU's su "exists" only for uids
     * the manager authorized, and that answer can change while the app runs, so
     * [chrootSupport] re-resolves it on every read instead of caching it here.
     */
    private val chrootBase = when {
        !File(nativeLibraryDir, "libruri.so").isFile -> ChrootBase.DeviceUnsupported
        else -> ChrootBase.Askable
    }

    private val rootAccessController = RootAccessController(
        askable = chrootBase == ChrootBase.Askable,
    )
    val rootAccess: StateFlow<RootAccess> = rootAccessController.state

    private val _checks = MutableStateFlow(
        RuntimeChecks(chrootNg = RuntimeSupport.Checking, chroot = chrootSupport()),
    )
    val checks: StateFlow<RuntimeChecks> = _checks.asStateFlow()

    @Volatile
    private var deviceProbed = false
    private var chrootNgSupport: RuntimeSupport = RuntimeSupport.Checking

    private val probeDeferred = scope.async { probeChrootNgDevice() }

    init {
        scope.launch { rootAccessController.state.collect { updateChecks() } }
    }

    /**
     * The cached device checks; waits for the one-time chroot-ng probe when it is still
     * running. The chroot verdict is read live rather than from [_checks]: that flow only
     * refreshes through a collector, so right after [requestRoot] returns it can still say
     * Checking and a start would fail on a stale answer.
     */
    suspend fun checksNow(): RuntimeChecks {
        probeDeferred.await()
        return RuntimeChecks(
            chrootNg = if (deviceProbed) chrootNgSupport else RuntimeSupport.Checking,
            chroot = chrootSupport(),
        )
    }

    /**
     * Asks the device for root on behalf of the chroot runtime. Safe to call repeatedly: every
     * call re-verifies the grant. The request runs only on devices with the ruri engine.
     */
    suspend fun requestRoot(): SuDiagnostics? {
        var diagnostics: SuDiagnostics? = null
        rootAccessController.request {
            // Resolved per request, not once: a su that appeared after startup — or one
            // KernelSU's sucompat only shows to an authorized uid — must be found here.
            val su = findSuPath()
            if (su == null) {
                val manager = detectRootManager(app)
                if (manager != null) {
                    return@request RootAccess.ManagerGrantRequired(manager)
                }
                val attempt = SuProbeResult(null, false, null, false, "su was not found on the app PATH")
                diagnostics = attempt.diagnostics()
                Log.w(
                    TAG,
                    "su probe ${attempt.access}: path=null spawned=false exit=null timedOut=false output=${attempt.output}",
                )
                return@request attempt.access
            }
            val attempt = withContext(Dispatchers.IO) { probeSu(su, REQUEST_TIMEOUT_MS) }
            diagnostics = attempt.diagnostics()
            if (attempt.access != RootAccess.Allowed) {
                Log.w(
                    TAG,
                    "su probe ${attempt.access}: path=$su spawned=${attempt.spawned} " +
                        "exit=${attempt.exitCode} timedOut=${attempt.timedOut} " +
                        "output=${suOutputHead(attempt.output)}",
                )
            }
            attempt.access
        }
        return diagnostics
    }

    /**
     * The support verdict for [environment]'s runtime on this device and rootfs. Device checks
     * come from [checksNow]; a rootfs environment additionally needs a rootfs whose binaries
     * are AArch64, the only architecture the runtimes can execute.
     */
    suspend fun environmentSupport(environment: LinuxEnvironment): RuntimeSupport {
        val device = checksNow().of(environment.runtime)
        if (device != RuntimeSupport.Supported) return device
        return rootfsArchSupport(environment)
    }

    private suspend fun probeChrootNgDevice() {
        chrootNgSupport = probeChrootNg()
        deviceProbed = true
        updateChecks()
    }

    private fun updateChecks() {
        _checks.value = RuntimeChecks(
            chrootNg = if (deviceProbed) chrootNgSupport else RuntimeSupport.Checking,
            chroot = chrootSupport(),
        )
    }

    private fun chrootSupport(): RuntimeSupport = resolveChrootSupport(
        hasRuri = chrootBase == ChrootBase.Askable,
        suPath = findSuPath(),
        rootAccess = rootAccessController.state.value,
        detectRootManager = { detectRootManager(app) },
    )

    /** `libchrootng.so --probe`: exit 0 and a WORKS seccomp filter mean the in-process tier runs. */
    private suspend fun probeChrootNg(): RuntimeSupport {
        val binary = File(nativeLibraryDir, "libchrootng.so")
        if (!binary.isFile) return RuntimeSupport.DeviceUnsupported
        val result = withContext(Dispatchers.IO) {
            runProcess(listOf(binary.path, "--probe"), timeoutMs = PROBE_TIMEOUT_MS)
        }
        val works = result?.output?.let(::chrootNgProbeWorks) == true
        return if (result != null && result.exitCode == 0 && works) {
            RuntimeSupport.Supported
        } else {
            RuntimeSupport.DeviceUnsupported
        }
    }

    /**
     * Whether the environment's rootfs binaries could run under its runtime: both engines
     * execute AArch64 guests only. A rootfs whose binaries cannot be read reports
     * EnvironmentUnsupported — an unverifiable environment is not an offered one.
     */
    private fun rootfsArchSupport(environment: LinuxEnvironment): RuntimeSupport {
        val runtime = environment.runtime
        if (runtime != RuntimeKind.ChrootNg && runtime != RuntimeKind.Chroot) {
            return RuntimeSupport.Supported
        }
        val arch = rootfsArchitecture(environment) ?: return RuntimeSupport.EnvironmentUnsupported
        return if (arch == ElfArchitecture.Arm64) {
            RuntimeSupport.Supported
        } else {
            RuntimeSupport.EnvironmentUnsupported
        }
    }

    /** The ELF machine type of the first readable binary in the rootfs, or null. */
    private fun rootfsArchitecture(environment: LinuxEnvironment): ElfArchitecture? {
        val rootfs = File(app.filesDir, "environments/${environment.id}/rootfs")
        for (candidate in ROOTFS_BINARIES) {
            val file = File(rootfs, candidate)
            val header = runCatching { file.inputStream().use(::readHeader) }.getOrNull() ?: continue
            val arch = elfArchitecture(header)
            if (arch != ElfArchitecture.Unknown) return arch
        }
        return null
    }

    /** The first [ELF_HEADER_BYTES] of a file; short reads fill the rest with zeros. */
    private fun readHeader(input: java.io.InputStream): ByteArray {
        val buffer = ByteArray(ELF_HEADER_BYTES)
        var offset = 0
        while (offset < buffer.size) {
            val read = input.read(buffer, offset, buffer.size - offset)
            if (read < 0) break
            offset += read
        }
        return buffer
    }

    private enum class ChrootBase { Askable, DeviceUnsupported }

    private data class ProcessResult(val exitCode: Int, val output: String)

    /** Runs [argv] with no inherited environment, discarding nothing the caller needs. */
    private fun runProcess(argv: List<String>, timeoutMs: Long): ProcessResult? {
        val process = try {
            ProcessBuilder(argv).apply {
                environment().clear()
                environment()["PATH"] = "/system/bin:/system/xbin"
                redirectErrorStream(true)
            }.start()
        } catch (e: Exception) {
            return null
        }
        val output = ProcessOutputDrain(process, OUTPUT_LIMIT).also { it.start() }
        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
            output.finish()
            return null
        }
        return ProcessResult(process.exitValue(), output.finish())
    }

    private companion object {
        const val TAG = "RuntimeProbe"
        const val PROBE_TIMEOUT_MS = 20_000L
        /** Long enough for a person to read and answer a Magisk dialog; su itself may give up sooner. */
        const val REQUEST_TIMEOUT_MS = 60_000L
        const val ELF_HEADER_BYTES = 20
        const val OUTPUT_LIMIT = 64 * 1024
        val ROOTFS_BINARIES = listOf(
            "bin/sh", "bin/bash", "bin/busybox",
            "usr/bin/sh", "usr/bin/bash", "usr/bin/env",
        )
    }
}

/**
 * What one su invocation produced: whether the process spawned at all, its exit code
 * (null when killed or still running at the deadline), whether the deadline hit, and
 * the merged standard output and error, bounded. [rooted] is the verdict libsu uses:
 * a `uid=0` line in the output, never the exit code — su implementations disagree on
 * what exit status a successful root shell reports.
 */
internal data class SuProbeResult(
    val suPath: String?,
    val spawned: Boolean,
    val exitCode: Int?,
    val timedOut: Boolean,
    val output: String,
) {
    fun diagnostics(): SuDiagnostics? = if (access == RootAccess.Allowed) null else SuDiagnostics(
        step = SuStep.Check,
        kind = suFailureKind(spawned, timedOut, exitCode),
        suPath = suPath,
        exitCode = exitCode,
        output = suOutputHead(output),
    )

    val rooted: Boolean
        get() = access == RootAccess.Allowed

    val access: RootAccess
        get() = when {
            !spawned || timedOut -> RootAccess.Failed
            output.lineSequence().any { line ->
                line.startsWith("uid=0") && line.getOrNull(5).let { it == null || it == '(' || it.isWhitespace() }
            } -> RootAccess.Allowed
            exitCode == 0 -> RootAccess.Failed
            else -> RootAccess.Refused
        }
}

private const val PROBE_OUTPUT_LIMIT = 64 * 1024

/**
 * Drains a child process' output without relying on end of file: a descendant can
 * keep the pipe open after the child exits, so EOF may never arrive — and closing
 * our end does not reliably wake a reader already blocked on it. The drain thread
 * polls [java.io.InputStream.available], which never blocks, appends every byte it
 * finds, and [finish] stops it after one last sweep; whatever the child wrote is
 * captured whole, newline or not.
 */
internal class ProcessOutputDrain(
    private val process: Process,
    private val limit: Int,
) {
    private val buffer = ByteArrayOutputStream()
    @Volatile private var finishing = false
    private val done = CountDownLatch(1)

    private val thread = Thread({
        val input = process.inputStream
        val chunk = ByteArray(DRAIN_CHUNK)
        try {
            while (true) {
                var idle = true
                while (true) {
                    val avail = input.available()
                    if (avail <= 0) break
                    val read = input.read(chunk, 0, minOf(chunk.size, avail))
                    if (read <= 0) break
                    idle = false
                    append(chunk, 0, read)
                }
                if (finishing) break
                if (idle) Thread.sleep(DRAIN_POLL_MS)
            }
        } catch (e: Exception) {
            // A closed stream ends the drain; what was captured stays.
        } finally {
            done.countDown()
        }
    }).apply { isDaemon = true }

    fun start() {
        thread.start()
    }

    /** Stops draining and returns the captured output, bounded to [limit] bytes. */
    fun finish(): String {
        finishing = true
        done.await(DRAIN_WAIT_MS, TimeUnit.MILLISECONDS)
        drainRemaining()
        runCatching { process.inputStream.close() }
        return synchronized(buffer) { String(buffer.toByteArray(), Charsets.UTF_8) }
    }

    /**
     * Takes whatever the drain thread has not consumed yet; safe beside it — a byte
     * read once is appended once. Bounded so a flooding descendant cannot spin here.
     */
    private fun drainRemaining() {
        val input = process.inputStream
        val chunk = ByteArray(DRAIN_CHUNK)
        var sweeps = 0
        while (sweeps++ < MAX_DRAIN_SWEEPS) {
            val avail = runCatching { input.available() }.getOrDefault(0)
            if (avail <= 0) return
            val read = runCatching { input.read(chunk, 0, minOf(chunk.size, avail)) }
                .getOrDefault(-1)
            if (read <= 0) return
            append(chunk, 0, read)
        }
    }

    private fun append(chunk: ByteArray, from: Int, to: Int) {
        synchronized(buffer) {
            val room = limit - buffer.size()
            if (room > 0) buffer.write(chunk, from, minOf(to - from, room))
        }
    }

    private companion object {
        const val DRAIN_CHUNK = 8 * 1024
        const val DRAIN_POLL_MS = 10L
        const val DRAIN_WAIT_MS = 2_000L
        const val MAX_DRAIN_SWEEPS = 64
    }
}

/**
 * The libsu-style root probe (topjohnwu/libsu `ShellImpl.shellCheck`): spawn [suPath]
 * with the caller's environment intact — KernelSU's su rebuilds PATH from what it
 * inherits, so a cleared environment leaves it only its own bin directory — then write
 * `id` and `exit` to its standard input. su with no arguments runs a shell that reads
 * commands from stdin on Magisk, KernelSU and APatch alike, while `-c` handling differs
 * between them, so nothing is passed on the command line. The merged output is captured
 * on a reader thread so a chatty su cannot stall the wait.
 *
 * [environment] replaces the inherited environment when non-null; production passes
 * null and unit tests pass an explicit map.
 */
internal fun probeSu(
    suPath: String,
    timeoutMs: Long,
    environment: Map<String, String>? = null,
): SuProbeResult {
    val process = try {
        ProcessBuilder(listOf(suPath)).apply {
            environment?.let {
                environment().clear()
                environment().putAll(it)
            }
            redirectErrorStream(true)
        }.start()
    } catch (e: IOException) {
        return SuProbeResult(suPath, false, null, false, e.toString())
    }
    try {
        // `use` closes the pipe: the shell sees end of file after `exit` regardless.
        process.outputStream.use { it.write("id\nexit\n".toByteArray(Charsets.UTF_8)) }
    } catch (e: IOException) {
        // The su may exit before reading its commands; its exit status describes that.
    }
    val output = ProcessOutputDrain(process, PROBE_OUTPUT_LIMIT).also { it.start() }
    val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
    if (!finished) {
        process.destroyForcibly()
        process.waitFor(5, TimeUnit.SECONDS)
    }
    return SuProbeResult(
        suPath = suPath,
        spawned = true,
        exitCode = if (finished) process.exitValue() else null,
        timedOut = !finished,
        output = output.finish(),
    )
}

/**
 * Whether `libchrootng.so --probe` output reports a working seccomp filter. The verdict lines
 * are indented ("  filter RET_ERRNO    WORKS"), so each line is trimmed of leading whitespace
 * before the `filter` prefix and `WORKS` marker are checked.
 */
internal fun chrootNgProbeWorks(output: String): Boolean =
    output.lineSequence().any { line ->
        val trimmed = line.trimStart()
        trimmed.startsWith("filter") && trimmed.contains("WORKS")
    }

/**
 * Resolves chroot availability from ruri presence, live PATH su discovery, root access state
 * and installed root manager detection. When su is absent on PATH, a detected root manager
 * keeps the chroot option visible with [RuntimeSupport.RootManagerGrantRequired] instead of
 * [RuntimeSupport.NotRooted].
 */
internal fun resolveChrootSupport(
    hasRuri: Boolean,
    suPath: String?,
    rootAccess: RootAccess,
    detectRootManager: () -> String?,
): RuntimeSupport {
    if (!hasRuri) return RuntimeSupport.DeviceUnsupported
    if (suPath == null) {
        val manager = detectRootManager()
        return if (manager != null) {
            RuntimeSupport.RootManagerGrantRequired(manager)
        } else {
            RuntimeSupport.NotRooted
        }
    }
    return when (rootAccess) {
        RootAccess.Unasked, is RootAccess.ManagerGrantRequired -> RuntimeSupport.Unasked
        RootAccess.Checking -> RuntimeSupport.Checking
        RootAccess.Allowed -> RuntimeSupport.Supported
        RootAccess.Refused -> RuntimeSupport.RootRefused
        RootAccess.Failed -> RuntimeSupport.RootFailed
    }
}

/** The process-wide [RuntimeProbe]; the backend and the creation screens share it. */
internal object RuntimeProbes {
    @Volatile
    private var instance: RuntimeProbe? = null

    fun probe(context: Context): RuntimeProbe = instance ?: synchronized(this) {
        instance ?: RuntimeProbe(context.applicationContext).also { instance = it }
    }
}
