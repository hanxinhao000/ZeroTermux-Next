package dev.zerotermux.environment.data

import android.content.Context
import android.os.Build
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeChecks
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeSupport
import dev.zerotermux.runtime.ElfArchitecture
import dev.zerotermux.runtime.data.elfArchitecture
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The real runtime checks, replacing [MockRuntimeProbe] while mock data is off. Device-level
 * results are probed once and cached for the process — root can be revoked and a system update
 * can change support, but a process restart is frequent enough that re-probing every launch is
 * not worth the su and --probe subprocess cost; [verify] re-checks on demand for start().
 *
 * - chroot-ng: the packaged `libchrootng.so --probe` reports kernel, seccomp-filter and execmem
 *   support; it only exists for arm64, so its absence already means DeviceUnsupported.
 * - chroot (ruri): `su -c id` must answer uid=0 within a timeout; the packaged `libruri.so`
 *   must exist. Rootfs-side checks (matching CPU architecture) run per environment.
 */
internal class RuntimeProbe(context: Context) {

    private val app = context.applicationContext
    private val nativeLibraryDir = app.applicationInfo.nativeLibraryDir
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    /** Optimistic until the probe finishes; screens may briefly offer what the device then refuses. */
    private val _checks = MutableStateFlow(RuntimeChecks())
    val checks: StateFlow<RuntimeChecks> = _checks.asStateFlow()

    @Volatile
    private var probed = false

    init {
        scope.launch { probeDevice() }
    }

    /** The cached device checks; runs the probe first when it has not finished yet. */
    suspend fun checksNow(): RuntimeChecks {
        if (!probed) probeDevice()
        return _checks.value
    }

    /**
     * The support verdict for [environment]'s runtime on this device and rootfs. Device checks
     * come from [checksNow]; a rootfs environment additionally needs a rootfs whose binaries
     * match what the runtime can execute — chroot-ng only runs AArch64 guests, chroot runs the
     * device's own architecture.
     */
    suspend fun environmentSupport(environment: LinuxEnvironment): RuntimeSupport {
        val device = checksNow().of(environment.runtime)
        if (device != RuntimeSupport.Supported) return device
        return rootfsArchSupport(environment)
    }

    private suspend fun probeDevice() {
        mutex.withLock {
            if (probed) return
            val chrootNg = probeChrootNg()
            val chroot = probeChroot()
            _checks.value = RuntimeChecks(chrootNg = chrootNg, chroot = chroot)
            probed = true
        }
    }

    /** `libchrootng.so --probe`: exit 0 and a WORKS seccomp filter mean the in-process tier runs. */
    private suspend fun probeChrootNg(): RuntimeSupport {
        val binary = File(nativeLibraryDir, "libchrootng.so")
        if (!binary.isFile) return RuntimeSupport.DeviceUnsupported
        val result = withContext(Dispatchers.IO) {
            runProcess(listOf(binary.path, "--probe"), timeoutMs = PROBE_TIMEOUT_MS)
        }
        val works = result?.output?.lineSequence()?.any {
            it.startsWith("filter") && it.contains("WORKS")
        } == true
        return if (result != null && result.exitCode == 0 && works) {
            RuntimeSupport.Supported
        } else {
            RuntimeSupport.DeviceUnsupported
        }
    }

    /** chroot needs su answering as root plus the packaged ruri binary. */
    private suspend fun probeChroot(): RuntimeSupport {
        if (!File(nativeLibraryDir, "libruri.so").isFile) {
            return RuntimeSupport.DeviceUnsupported
        }
        val result = withContext(Dispatchers.IO) {
            runProcess(listOf("su", "-c", "id"), timeoutMs = SU_TIMEOUT_MS)
        }
        val rooted = result?.output?.lineSequence()?.any { it.startsWith("uid=0") } == true
        return if (rooted) RuntimeSupport.Supported else RuntimeSupport.NotRooted
    }

    /**
     * Whether the environment's rootfs binaries could run under its runtime: chroot-ng executes
     * AArch64 guests only; chroot executes the device's own architecture. Unreadable or missing
     * binaries stay Supported — the launch itself reports what cannot run.
     */
    private fun rootfsArchSupport(environment: LinuxEnvironment): RuntimeSupport {
        val runtime = environment.runtime
        if (runtime != RuntimeKind.ChrootNg && runtime != RuntimeKind.Chroot) {
            return RuntimeSupport.Supported
        }
        val arch = rootfsArchitecture(environment) ?: return RuntimeSupport.Supported
        val required = when (runtime) {
            RuntimeKind.ChrootNg -> ElfArchitecture.Arm64
            else -> deviceArchitecture()
        }
        return if (arch == required) RuntimeSupport.Supported else RuntimeSupport.EnvironmentUnsupported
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

    private fun deviceArchitecture(): ElfArchitecture = when {
        Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a" -> ElfArchitecture.Arm64
        Build.SUPPORTED_ABIS.firstOrNull() == "x86_64" -> ElfArchitecture.X86_64
        else -> ElfArchitecture.Unknown
    }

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
        val output = StringBuilder()
        val reader = Thread {
            runCatching {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { if (output.length < OUTPUT_LIMIT) output.appendLine(it) }
                }
            }
        }
        reader.isDaemon = true
        reader.start()
        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
            reader.join(1_000)
            return null
        }
        reader.join(1_000)
        return ProcessResult(process.exitValue(), output.toString())
    }

    private companion object {
        const val PROBE_TIMEOUT_MS = 20_000L
        const val SU_TIMEOUT_MS = 8_000L
        const val ELF_HEADER_BYTES = 20
        const val OUTPUT_LIMIT = 64 * 1024
        val ROOTFS_BINARIES = listOf(
            "bin/sh", "bin/bash", "bin/busybox",
            "usr/bin/sh", "usr/bin/bash", "usr/bin/env",
        )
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
