package dev.zerotermux.environment.data

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.core.content.ContextCompat
import com.github.luben.zstd.ZstdOutputStream
import dev.zerotermux.common.deleteTree
import dev.zerotermux.common.listDirEntries
import dev.zerotermux.environment.ExportJob
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeSupport
import dev.zerotermux.runtime.ChrootBind
import dev.zerotermux.runtime.ElfArchitecture
import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.runtime.RuntimePaths
import dev.zerotermux.runtime.TERMUX_PREFIX
import dev.zerotermux.runtime.data.ChrootLaunch
import dev.zerotermux.runtime.data.ChrootNgLaunch
import dev.zerotermux.runtime.data.ProotLaunch
import dev.zerotermux.runtime.data.ZtLib
import dev.zerotermux.runtime.data.runtimePaths
import dev.zerotermux.runtime.feedStdinScript
import dev.zerotermux.report.sanitizeReportText
import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import org.json.JSONObject

/**
 * Writes a real backup package for an environment (doc/runtime.md, "备份的导入与导出"):
 * a stopped distro environment is packed by tar running inside its own runtime — PRoot and
 * chroot-ng through the engine with fake root, chroot through su on the host so root-owned
 * files and special bits survive — while the Termux environment packs its usr/home prefix
 * through its usual PRoot launch. The tar stream is zstd-compressed into the destination the
 * person picked; progress counts the compressed bytes actually written and [cancel]
 * kills the packer.
 *
 * The package layout matches what [BackupProbe] reads back on import: zerotermux-next.json
 * at the root plus rootfs/ for a distro, or the original data/data/com.termux/files tree
 * for Termux.
 */
internal class EnvironmentExporter(
    private val filesDir: File,
    private val paths: RuntimePaths,
    private val scope: CoroutineScope,
    private val appVersion: String,
    private val deviceArch: ElfArchitecture,
    private val startService: () -> Unit,
    private val readMounts: () -> String? = { procMounts() },
    /**
     * Whether this device can run the chroot-ng engine; PRoot environments pack through it
     * when it can because its in-process seccomp beats PRoot's ptrace loop several times
     * over. Defaults to false so tests and unusual constructions keep the PRoot packer.
     */
    private val chrootNgPackable: suspend () -> Boolean = { false },
    private val launch: (LaunchSpec) -> Process = { spec ->
        ProcessBuilder(listOf(spec.executable) + spec.arguments).apply {
            environment().clear()
            environment().putAll(spec.environment)
            directory(File(spec.workingDirectory))
        }.start()
    },
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    /** Where one environment's export stands; terminal states stay until the next export. */
    private val _states = MutableStateFlow<Map<Long, ExportJob>>(emptyMap())
    val states: StateFlow<Map<Long, ExportJob>> = _states

    private val _activeJobs = MutableStateFlow(0)
    val activeJobs: StateFlow<Int> = _activeJobs

    private class JobHandle {
        @Volatile var process: Process? = null
        @Volatile var cancelled = false
        val done = CompletableDeferred<Unit>()
    }

    private val jobs = ConcurrentHashMap<Long, JobHandle>()

    private fun setState(id: Long, job: ExportJob?) {
        _states.update { if (job == null) it - id else it + (id to job) }
    }

    /** Whether an export for [id] is still running. */
    fun exporting(id: Long): Boolean = jobs[id]?.done?.isCompleted == false

    /** Signals [id]'s running export to stop; the partial destination document is removed by the export itself. */
    fun cancel(id: Long) {
        jobs[id]?.let { handle ->
            // The flag and the process read must move with runExport's launch hand-off
            // under one monitor; split apart, a cancel between them kills nothing.
            synchronized(handle) {
                handle.cancelled = true
                handle.process?.destroy()
            }
        }
    }

    /** Ids with an export still running; the install service's timeout cancels them all. */
    fun activeIds(): List<Long> = jobs.filterValues { !it.done.isCompleted }.keys.toList()

    /**
     * Exports [environment] to the stream [openOutput] opens (a SAF document in the app).
     * Returns false when the export could not run or was cancelled; the reason is in [states].
     * Every non-success removes the picked document through [deleteOutput] — a false or
     * cancelled export must not leave a partial file behind — and a document that cannot
     * be removed turns the outcome into an I/O failure so the leftover is reported.
     */
    suspend fun export(
        environment: LinuxEnvironment,
        displayName: String,
        openOutput: () -> OutputStream?,
        deleteOutput: () -> Boolean,
    ): Boolean {
        val id = environment.id
        if (exporting(id)) {
            if (!deleteOutput()) {
                runCatching { Log.w(TAG, "could not remove export destination for environment $id") }
            }
            return false
        }
        _activeJobs.update { it + 1 }
        // A chroot pack must not race a session mount: launches for the
        // environment refuse while the gate holds its id, from the plan check
        // through the last tar byte. Other runtimes pack without ruri mounts
        // and need no gate.
        val gated = environment.runtime == RuntimeKind.Chroot
        if (gated) ChrootExportGate.begin(id)
        try {
            startService()
            val ok = withContext(dispatcher) { runExport(environment, displayName, openOutput) }
            if (!ok && !deleteOutput()) {
                setState(id, ExportJob.Failed(ExportJob.Reason.Io))
            }
            return ok
        } finally {
            if (gated) ChrootExportGate.end(id)
            _activeJobs.update { it - 1 }
        }
    }

    private suspend fun runExport(
        environment: LinuxEnvironment,
        displayName: String,
        openOutput: () -> OutputStream?,
    ): Boolean {
        val id = environment.id
        val context = coroutineContext
        fun checkActive() {
            if (!context.isActive) throw CancellationException()
        }
        val plan = try {
            exportPlan(environment, displayName)
        } catch (e: Exception) {
            runCatching { Log.w(TAG, "export plan failed for environment ${environment.id}", e) }
            null
        } ?: run {
            setState(id, ExportJob.Failed(ExportJob.Reason.Unsupported))
            return false
        }
        val handle = JobHandle()
        jobs[id] = handle
        val out = try {
            openOutput()
        } catch (e: Exception) {
            null
        }
        if (out == null) {
            plan.cleanup()
            jobs.remove(id)
            setState(id, ExportJob.Failed(ExportJob.Reason.Io))
            return false
        }
        setState(id, ExportJob.Running(0))
        var packed = 0L
        try {
            // The cancelled check and the process hand-off share cancel()'s monitor: a
            // cancel that already ran keeps the packer from ever starting.
            val process = synchronized(handle) {
                if (handle.cancelled) null else launch(plan.spec).also { handle.process = it }
            }
            if (process == null) {
                setState(id, ExportJob.Failed(ExportJob.Reason.Cancelled))
                return false
            }
            // su specs carry their tar command on stdin; feed it before the packer can block on it.
            process.feedStdinScript(plan.spec)
            val stderr = File(filesDir, "export-$id.log")
            val input = process.inputStream
            val error = runCatching { process.errorStream }.getOrNull()
            val errorJob = error?.let {
                scope.launch(dispatcher) {
                    runCatching {
                        it.buffered().use { s -> s.copyTo(java.io.FileOutputStream(stderr)) }
                    }
                }
            }
            var writeOk = false
            val exitCode = try {
                // packedBytes is what the destination document actually holds — the
                // compressed stream — so "Packed N MB" matches the file the person sees,
                // not the several-times-larger uncompressed tar feed behind it. Writes
                // go straight to the wrapped stream: FilterOutputStream's bulk write
                // fans out to write(int) per byte, which would count everything twice.
                val counting = object : FilterOutputStream(out) {
                    override fun write(b: Int) {
                        out.write(b)
                        packed++
                    }

                    override fun write(b: ByteArray, off: Int, len: Int) {
                        out.write(b, off, len)
                        packed += len
                    }
                }
                exportCompressor(counting.buffered()).use { zst ->
                    val buffer = ByteArray(EXPORT_BUFFER_BYTES)
                    var lastProgressAt = 0L
                    var lastProgressPacked = 0L
                    var flushWindowBytes = EXPORT_FLUSH_INPUT_BYTES
                    var pendingFlushBytes = 0L
                    var packedAtLastCheck = 0L
                    while (true) {
                        checkActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        zst.write(buffer, 0, read)
                        pendingFlushBytes += read
                        if (pendingFlushBytes >= flushWindowBytes) {
                            pendingFlushBytes = 0
                            // Multi-worker zstd parks compressed output inside its job
                            // pipeline until a job boundary (~34 MiB of input at level 9),
                            // so a smaller feed writes nothing to the document until
                            // close. While packed stays put the loop flushes to force a
                            // boundary — and doubles the check window each time, so the
                            // flushes stop once jobs complete on their own. A fixed
                            // cadence instead keeps chopping jobs and measured ~4x
                            // slower on compressible input.
                            if (packed == packedAtLastCheck) {
                                zst.flush()
                                flushWindowBytes *= 2
                            }
                            packedAtLastCheck = packed
                        }
                        // Progress is a UI signal, not a byte counter: publishing every
                        // read chunk recompose-storms the details page and starves the
                        // nice-20 packer on multi-core devices, so it updates on a time
                        // cadence — and on compressed-byte growth, so an export that
                        // finishes inside one cadence window still reports real numbers.
                        val now = System.nanoTime()
                        val advanced = packed - lastProgressPacked >=
                            maxOf(lastProgressPacked / 2, EXPORT_PROGRESS_MIN_ADVANCE_BYTES)
                        if (now - lastProgressAt >= EXPORT_PROGRESS_INTERVAL_NS || advanced) {
                            setState(id, ExportJob.Running(packed))
                            lastProgressAt = now
                            lastProgressPacked = packed
                        }
                    }
                }
                // The encoder's tail flushes on close, after the loop's last chance to
                // publish — report the finished count so progress lands on the file's
                // real size instead of stopping short of it.
                setState(id, ExportJob.Running(packed))
                writeOk = true
                process.waitFor()
            } catch (e: CancellationException) {
                process.destroy()
                throw e
            } catch (e: IOException) {
                Log.w(TAG, "export write failed for environment $id", e)
                process.destroy()
                -1
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                process.destroy()
                -1
            } finally {
                runCatching { input.close() }
                runCatching { errorJob?.join() }
            }
            if (handle.cancelled) {
                setState(id, ExportJob.Failed(ExportJob.Reason.Cancelled))
                return false
            }
            if (!writeOk) {
                setState(id, ExportJob.Failed(ExportJob.Reason.Io))
                return false
            }
            if (exitCode != 0) {
                val detail = readStderrHead(stderr)
                Log.w(
                    TAG,
                    "export pack failed for environment $id (exit=$exitCode)" +
                        (detail?.let { ": $it" } ?: ""),
                )
                setState(
                    id,
                    ExportJob.Failed(ExportJob.Reason.Pack, exitCode = exitCode, detail = detail),
                )
                return false
            }
            setState(id, ExportJob.Done)
            return true
        } catch (e: CancellationException) {
            setState(id, ExportJob.Failed(ExportJob.Reason.Cancelled))
            return false
        } catch (e: IOException) {
            // A launch that cannot start (missing engine, refused exec) is an export failure,
            // not a crash; kill the packer if one did start and drop the partial destination.
            val detail = e.message?.takeIf { it.isNotBlank() }?.let { sanitizeReportText(it, emptyList()) }
            Log.w(TAG, "export failed for environment $id", e)
            handle.process?.destroy()
            setState(id, ExportJob.Failed(ExportJob.Reason.Pack, detail = detail))
            return false
        } finally {
            jobs.remove(id)
            plan.cleanup()
            handle.done.complete(Unit)
            runCatching { out.close() }
        }
    }

    /** What one export needs on disk while it runs; [cleanup] removes the scratch files. */
    private inner class ExportPlan(
        val spec: LaunchSpec,
        private val scratch: List<File>,
    ) {
        fun cleanup() {
            scratch.forEach { runCatching { deleteTree(it.toPath()) } }
        }
    }

    /**
     * The launch that produces this environment's tar stream, or null when the runtime cannot
     * pack (AVF, a plugin runtime, a missing tar binary, chroot without su).
     */
    private suspend fun exportPlan(environment: LinuxEnvironment, displayName: String): ExportPlan? =
        when (environment.runtime) {
            RuntimeKind.Termux -> termuxPlan(environment, displayName)
            RuntimeKind.PRoot, RuntimeKind.ChrootNg, RuntimeKind.Chroot -> distroPlan(environment, displayName)
            RuntimeKind.Avf, RuntimeKind.Plugin -> null
        }

    // ---- distro environments ----------------------------------------------------

    /**
     * envDir holds rootfs/ plus the install bookkeeping; the package wants only
     * zerotermux-next.json and rootfs/, so the manifest is written next to rootfs and tar
     * names exactly those two. Top-level entries that are mounts or pseudo-filesystems stay
     * out; a leftover mount under rootfs refuses the export instead of packing it.
     */
    private suspend fun distroPlan(environment: LinuxEnvironment, displayName: String): ExportPlan? {
        val id = environment.id
        val envDir = File(filesDir, "environments/$id")
        val rootfs = File(envDir, "rootfs")
        if (!rootfs.isDirectory) return null
        val mounts = readMounts() ?: return null
        if (ChrootLaunch.mountsUnder(rootfs.canonicalPath, mounts).isNotEmpty()) return null
        val manifest = File(envDir, MANIFEST_NAME)
        manifest.writeText(
            distroManifestJson(
                name = displayName,
                distributionId = environment.rootfs?.distribution
                    ?: environment.distribution.name.lowercase(),
                release = environment.rootfs?.release.orEmpty(),
                arch = archId(deviceArch),
                runtime = environment.runtime,
                createdAt = System.currentTimeMillis(),
                appVersion = appVersion,
            ),
        )
        val tops = rootfsTopEntries(rootfs)
        val members = listOf(MANIFEST_NAME) + tops.map { "rootfs/$it" }
        // Never pack the app's own bound helper library (or PRoot's 000 placeholder for it).
        val guestLibExclude = "rootfs/${ZtLib.guestDir(termux = false).removePrefix("/")}"
        val scratch = mutableListOf<File>(manifest)
        return when (environment.runtime) {
            RuntimeKind.Chroot -> {
                if (paths.suPath == null) return null
                // Host tar cannot store unix sockets — toybox dies on type '140000' and
                // the whole export fails (the census hit this on Arch's gpg-agent
                // sockets). find lists them so tar can exclude exactly those paths; the
                // raw list still reaches the export log so skipped sockets stay on record.
                val socketsRaw = File(filesDir, "export-$id-sockets.txt")
                val socketsXcl = File(filesDir, "export-$id-sockets.xcl")
                scratch += socketsRaw
                scratch += socketsXcl
                // tar reads the raw disk, where a never-started (or just switched-over)
                // rootfs still holds PRoot's link2symlink groups: members and
                // ".l2s." names are symlinks to absolute host paths that dangle in the
                // restored environment. The same su pass that runs tar first restores
                // the groups to real hard links — the state a chroot rootfs is meant
                // to be in anyway; PRoot and chroot-ng resolve the groups inside their
                // engines, so only this runtime needs the host-side pass.
                val script = buildString {
                    ChrootHardlinks.plan(rootfs).takeIf { it.isNotEmpty() }?.let { append(it) }
                    append(
                        chrootExportScript(
                            envDir, tops, members, guestLibExclude, socketsRaw, socketsXcl, rootfs,
                        ),
                    )
                }
                ExportPlan(ChrootLaunch.suScriptSpec(paths, script), scratch)
            }
            RuntimeKind.PRoot, RuntimeKind.ChrootNg -> {
                val tar = guestTar(rootfs) ?: return null
                // The guest sees envDir at /ztpkg: the manifest sits at its root and
                // rootfs/ is the environment's own filesystem. Both engines bind for
                // real, so the guest path needs a directory inside the rootfs to land on.
                val metaDir = File(rootfs, EXPORT_META_DIR)
                metaDir.mkdirs()
                scratch += metaDir
                val args = mutableListOf("--exclude=$guestLibExclude", "-cf", "-", "-C", GUEST_META)
                args += members
                val binds = listOf(ChrootBind(envDir.path, GUEST_META))
                // chroot-ng's -l reads the same .l2s on-disk format PRoot writes, so a
                // PRoot environment's rootfs packs through it identically — hard-link
                // groups included — at a fraction of PRoot's ptrace cost. The archive
                // also carries the .l2s storage files as literal members, which the
                // unpacker already handles; devices without a working chroot-ng keep
                // the PRoot packer.
                val spec = if (environment.runtime == RuntimeKind.ChrootNg || chrootNgPackable()) {
                    ChrootNgLaunch.rootfsLaunch(
                        paths = paths,
                        rootfs = rootfs.path,
                        program = tar,
                        args = args,
                        fakeRoot = true,
                        binds = binds,
                        workDir = "/",
                    )
                } else {
                    ProotLaunch.rootfsLaunch(
                        paths = paths,
                        rootfs = rootfs.path,
                        program = tar,
                        args = args,
                        fakeRoot = true,
                        binds = binds,
                        workDir = "/",
                    )
                }
                ExportPlan(spec, scratch)
            }
            else -> null
        }
    }

    /** The tar binary inside the rootfs, as a guest path; null when the image has none. */
    private fun guestTar(rootfs: File): String? = when {
        File(rootfs, "bin/tar").isFile -> "/bin/tar"
        File(rootfs, "usr/bin/tar").isFile -> "/usr/bin/tar"
        else -> null
    }

    /**
     * Top-level names under [rootfs] that belong in the package: everything except the
     * pseudo-filesystems runtime.md keeps out and the export meta dir itself. The listing
     * stays on nio Paths because File.listFiles aborts the process on names that are not
     * valid modified UTF-8; such a name reaches tar with replacement characters and the
     * pack fails honestly instead of crashing.
     */
    private fun rootfsTopEntries(rootfs: File): List<String> =
        listDirEntries(rootfs.toPath())
            .map { it.fileName.toString() }
            .filter { it !in EXPORT_EXCLUDED_TOP }
            .sorted()

    // ---- the Termux environment -------------------------------------------------

    /**
     * usr/ and home/ are bound into the guest at their fixed com.termux paths. PRoot's "/"
     * cannot be listed under this bind layout, so tar cannot -C there; instead envDir is
     * bound at the com.termux files dir and tar packs usr/, home/ and the manifest with
     * relative member names, while --transform restores the data/data/com.termux/files/
     * prefix the original backup layout needs. The manifest sits next to usr/ and home/
     * so it keeps its root-level name.
     */
    private fun termuxPlan(environment: LinuxEnvironment, displayName: String): ExportPlan? {
        val envDir = termuxEnvDir(filesDir, environment.id)
        val usr = File(envDir, "usr")
        val home = File(envDir, "home")
        if (!usr.isDirectory || !home.isDirectory) return null
        if (!File(usr, "bin/tar").isFile) return null
        val manifest = File(envDir, MANIFEST_NAME)
        manifest.writeText(
            termuxManifestJson(displayName, System.currentTimeMillis(), appVersion),
        )
        val prefix = TERMUX_FILES.removePrefix("/")
        val guestLibExclude = ZtLib.guestDir(termux = true).removePrefix("$TERMUX_FILES/")
        val spec = ProotLaunch.termuxLaunch(
            paths = paths,
            termuxDir = envDir.path,
            program = "$TERMUX_PREFIX/bin/tar",
            args = listOf(
                "--exclude=$guestLibExclude",
                "--transform", "s,^usr,$prefix/usr,",
                "--transform", "s,^home,$prefix/home,",
                "-cf", "-",
                "-C", TERMUX_FILES, "usr", "home", MANIFEST_NAME,
            ),
            extraEnv = emptyMap(),
            binds = listOf(ChrootBind(envDir.path, TERMUX_FILES)),
        )
        return ExportPlan(spec, listOf(manifest))
    }

    private fun readStderrHead(stderr: File): String? = try {
        if (!stderr.isFile) return null
        val lines = stderr.useLines(Charsets.UTF_8) { seq ->
            seq.map { it.trimEnd() }.filter { it.isNotEmpty() }.take(STDERR_HEAD_LINES).toList()
        }
        if (lines.isEmpty()) null else sanitizeReportText(lines.joinToString("\n"), emptyList())
    } catch (_: IOException) {
        null
    }

    companion object {
        const val TAG = "EnvExport"
        private const val STDERR_HEAD_LINES = 8
        const val MANIFEST_NAME = "zerotermux-next.json"
        const val GUEST_META = "/ztpkg"
        const val EXPORT_META_DIR = "ztpkg"
        const val TERMUX_FILES = "/data/data/com.termux/files"
        // ruri's umount marker is runtime state, not part of the rootfs: it would
        // otherwise be packed into every export taken after `ruri -U`.
        val EXPORT_EXCLUDED_TOP = setOf(
            "proc", "sys", "dev", "tmp", "run", EXPORT_META_DIR, ChrootLaunch.RURI_UMOUNTED_FILE,
        )

        /**
         * The compressor every export package is written with: zstd level 9, fanned across
         * the device's spare cores — libzstd compresses jobs on worker threads inside one
         * standard frame, so the backup stays a plain .zst any reader opens and still
         * finishes in seconds where the old single-threaded xz took minutes. Level 9 is
         * the highest level measured to keep total export time within ~5% of level 3 on
         * both a current and a low-end emulator, for about 10% smaller files; level 12
         * buys almost nothing more for a clearly slower encode. The frame checksum keeps
         * the integrity guarantee xz's CRC64 gave; memory stays a few MB per worker, far
         * under what the 48 MiB-heap floor could hold of an xz encoder.
         */
        internal fun exportCompressor(out: OutputStream): ZstdOutputStream =
            ZstdOutputStream(out.buffered(), EXPORT_ZSTD_LEVEL)
                .setWorkers(exportZstdWorkers())
                .setChecksum(true)

        /** One core stays free for the in-guest tar and the app itself. */
        internal fun exportZstdWorkers(): Int =
            (Runtime.getRuntime().availableProcessors() - 1).coerceIn(1, EXPORT_ZSTD_MAX_WORKERS)

        internal const val EXPORT_ZSTD_LEVEL = 9
        internal const val EXPORT_ZSTD_MAX_WORKERS = 4

        /** Read size for the packer pipe; larger than the pipe itself costs nothing. */
        private const val EXPORT_BUFFER_BYTES = 256 * 1024

        /** Progress publishes at ~5 Hz; faster only churns the UI and starves the packer. */
        private const val EXPORT_PROGRESS_INTERVAL_NS = 200_000_000L

        /** Compressed bytes that force a publish between timer ticks; the step scales with progress. */
        private const val EXPORT_PROGRESS_MIN_ADVANCE_BYTES = 256L * 1024

        /** First uncompressed-input window between parked-output checks; it doubles per flush. */
        private const val EXPORT_FLUSH_INPUT_BYTES = 4L * 1024 * 1024
    }
}

/**
 * The su script a chroot export feeds to the root shell. Host tar cannot store unix
 * sockets — toybox dies on type '140000' and the whole export fails — so [find] first
 * lists every socket under the packed tops into [socketsRaw], awk rewrites those paths
 * into literal tar `-X` patterns in [socketsXcl] (fnmatch metacharacters escaped, so a
 * socket named like a glob cannot exclude unrelated files), and tar packs the same
 * member argv as before with the sockets left out. The raw list is printed to stderr
 * after tar so skipped sockets land in the export log behind tar's own diagnostics;
 * a find or awk failure aborts before tar runs rather than packing a socket blind.
 *
 * Between the socket scan and tar sits the /proc/mounts guard: the plan-time
 * mountsUnder verdict alone leaves a window for a mount to land before the pack
 * starts, and whatever it holds — same-device binds included, which no tar option
 * excludes — would be archived. The guard re-takes that verdict inside su,
 * immediately before tar, and fails honestly instead. su keeps the app's mount
 * view — the namespace tar reads through — so the guard sees exactly what the
 * packer would cross.
 */
internal fun chrootExportScript(
    envDir: File,
    tops: List<String>,
    members: List<String>,
    guestLibExclude: String,
    socketsRaw: File,
    socketsXcl: File,
    rootfs: File,
): String = buildString {
    append("cd ").append(ChrootLaunch.shellQuote(envDir.path)).append('\n')
    if (tops.isEmpty()) {
        // find with no roots would scan "." — envDir itself — and print paths that
        // match nothing tar packs; an empty raw list keeps the -X file valid.
        append(": > ").append(ChrootLaunch.shellQuote(socketsRaw.path)).append('\n')
    } else {
        append("find")
        tops.forEach { append(' ').append(ChrootLaunch.shellQuote("rootfs/$it")) }
        append(" -type s -print > ").append(ChrootLaunch.shellQuote(socketsRaw.path))
            .append(" || exit $?").append('\n')
    }
    append("awk '").append(SOCKET_XCL_AWK).append("' ")
        .append(ChrootLaunch.shellQuote(socketsRaw.path))
        .append(" > ").append(ChrootLaunch.shellQuote(socketsXcl.path))
        .append(" || exit $?").append('\n')
    append(mountGuardScript(rootfs))
    append("tar --exclude=").append(ChrootLaunch.shellQuote(guestLibExclude))
        .append(" -X ").append(ChrootLaunch.shellQuote(socketsXcl.path))
        .append(" -cf -")
    members.forEach { append(' ').append(ChrootLaunch.shellQuote(it)) }
    append('\n')
    append("rc=${'$'}?\n")
    append("cat ").append(ChrootLaunch.shellQuote(socketsRaw.path)).append(" >&2\n")
    append("exit ${'$'}rc\n")
}

/**
 * The /proc/mounts guard [chrootExportScript] runs immediately before tar: the same
 * verdict the plan-time mountsUnder check takes, re-taken inside su so a mount
 * landing between plan and pack still fails honestly. The match arms are
 * unmountedSpec's — the escaped canonical path plus the path-tail anchor every
 * /proc/mounts alias spelling shares.
 */
private fun mountGuardScript(rootfs: File): String {
    val mountPoint = ChrootLaunch.procMountsEscape(rootfs.canonicalPath)
    val quoted = ChrootLaunch.shellQuote(mountPoint)
    val anchorArms = ChrootLaunch.mountAnchor(rootfs.canonicalPath)
        ?.let { "|*\"/$it\"|*\"/$it/\"*" }
        .orEmpty()
    return """
        while read -r device mount rest; do
            case "${'$'}mount" in
                $quoted|$quoted/*$anchorArms)
                    printf '%s\n' 'Mounts remain under the environment rootfs' >&2
                    exit 1 ;;
            esac
        done < /proc/mounts || exit 1
    """.trimIndent() + "\n"
}

/**
 * awk program turning socket paths into literal tar `-X` patterns: every fnmatch
 * metacharacter (* ? [ ] \) gets a backslash so the pattern matches only the socket
 * itself. Character comparisons only — toybox awk cannot compile a backslash regex,
 * and toybox sed cannot express the replacement portably.
 */
private val SOCKET_XCL_AWK =
    """{ out=""; for(i=1;i<=length(${ '$' }0);i++){c=substr(${ '$' }0,i,1);if(c=="*"||c=="?"||c=="["||c=="]"||c=="\\")out=out "\\" c;else out=out c}print out }"""

/**
 * Removes the SAF document a failed or cancelled export leaves behind; false when the
 * provider refuses, which the exporter reports as an I/O failure rather than a silent keep.
 */
internal fun deleteExportDocument(resolver: ContentResolver, document: Uri): Boolean =
    try {
        DocumentsContract.deleteDocument(resolver, document) != null
    } catch (e: Exception) {
        Log.w("EnvExport", "could not delete export document", e)
        false
    }

private fun archId(arch: ElfArchitecture): String = when (arch) {
    ElfArchitecture.Arm64 -> "arm64"
    ElfArchitecture.Arm -> "arm"
    ElfArchitecture.X86_64 -> "x86_64"
    ElfArchitecture.X86 -> "x86"
    ElfArchitecture.Unknown -> "unknown"
}

/** zerotermux-next.json for a distro export, per doc/runtime.md. */
internal fun distroManifestJson(
    name: String,
    distributionId: String,
    release: String,
    arch: String,
    runtime: RuntimeKind,
    createdAt: Long,
    appVersion: String,
): String = JSONObject()
    .put("format", "zerotermux-rootfs")
    .put("schema", 1)
    .put("name", name)
    .put("distribution", distributionId)
    .put("release", release)
    .put("arch", arch)
    .put("runtime", runtimeManifestName(runtime))
    .put("createdAt", createdAt)
    .put("appVersion", appVersion)
    .toString()

/** zerotermux-next.json for a Termux export; the original layout plus our manifest. */
internal fun termuxManifestJson(name: String, createdAt: Long, appVersion: String): String =
    JSONObject()
        .put("format", "zerotermux-backup")
        .put("schema", 1)
        .put("name", name)
        .put("createdAt", createdAt)
        .put("runtime", "termux")
        .put("appVersion", appVersion)
        .toString()

internal fun runtimeManifestName(runtime: RuntimeKind): String = when (runtime) {
    RuntimeKind.PRoot -> "proot"
    RuntimeKind.ChrootNg -> "chroot-ng"
    RuntimeKind.Chroot -> "chroot"
    RuntimeKind.Termux -> "termux"
    RuntimeKind.Avf -> "avf"
    RuntimeKind.Plugin -> "plugin"
}

/**
 * The process-wide [EnvironmentExporter]: the details page and the batch bar drive exports,
 * and [RootfsInstallService] keeps the process alive while one runs — they must share this
 * one instance.
 */
internal object EnvironmentExports {
    private const val TAG = "EnvExport"

    @Volatile
    private var instance: EnvironmentExporter? = null

    fun exporter(context: Context): EnvironmentExporter = instance ?: synchronized(this) {
        instance ?: create(context.applicationContext).also { instance = it }
    }

    private fun create(app: Context): EnvironmentExporter {
        val paths = runtimePaths(app)
        val probe = RuntimeProbes.probe(app)
        return EnvironmentExporter(
            filesDir = app.filesDir,
            paths = paths,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            appVersion = runCatching {
                app.packageManager.getPackageInfo(app.packageName, 0).versionName
            }.getOrNull().orEmpty(),
            deviceArch = deviceArch(),
            chrootNgPackable = {
                probe.checksNow().chrootNg == RuntimeSupport.Supported
            },
            startService = {
                try {
                    ContextCompat.startForegroundService(
                        app,
                        Intent(app, RootfsInstallService::class.java),
                    )
                } catch (e: IllegalStateException) {
                    Log.w(TAG, "export service start refused", e)
                }
            },
        )
    }

    /** The device CPU in the same terms the backup inspection compares against. */
    internal fun deviceArch(): ElfArchitecture = ElfArchitecture.Arm64

    /** The probe-time arch read used by backup inspection before an exporter exists. */
    fun deviceArchProbe(context: Context): ElfArchitecture = deviceArch()
}
