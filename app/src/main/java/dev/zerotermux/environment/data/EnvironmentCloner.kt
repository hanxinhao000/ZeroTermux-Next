package dev.zerotermux.environment.data

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import dev.zerotermux.common.deleteTree
import dev.zerotermux.common.plainText
import dev.zerotermux.environment.CloneJob
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentClone
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.TERMUX_FILES_ENTRY_PREFIX
import dev.zerotermux.environment.ExportJob
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RootfsSource
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.UnpackFailure
import dev.zerotermux.environment.label
import dev.zerotermux.plugins.data.PluginHosts
import dev.zerotermux.runtime.TERMUX_FILES
import dev.zerotermux.runtime.data.RootfsSetup
import dev.zerotermux.terminal.data.RealSessions
import java.io.File
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/**
 * Clones an installed, stopped environment into a new one without a file in between:
 * the export packer streams the source's backup tar straight into the unpacker, which
 * writes the new environment's staging tree — the same plan and the same safety rules an
 * export file and an import would meet, minus the archive on disk (doc/runtime.md). The
 * new record comes from the backend's [EnvironmentBackend.cloneEnvironment]; its name
 * follows the duplicate rule environment creation uses; sessions, run state and
 * lastUsedAt start fresh, and the plugin scope entries naming the source gain the clone.
 *
 * Preconditions mirror export's: the source must be installed and fully stopped — a
 * running or starting environment, or one a live session still belongs to, is refused
 * like a running export would be — and a runtime that cannot pack refuses the same way
 * [EnvironmentExporter.canExport] reports. The space check uses the source's own size
 * estimate before a byte is packed. While the pack runs the source id sits in
 * [ExportGate], so no session or plugin launch can write into the tree tar reads.
 *
 * Progress is the unpacker's uncompressed byte count against that estimate; [cancel]
 * kills the packer and the unpack, and every failure removes the partial environment
 * through the backend's own delete. A process killed mid-clone leaves only the staging
 * tree under filesDir/clone, which [resumeInterrupted] sweeps; the half-written
 * environment then reads as not-installed and a normal install converges it.
 */
internal class EnvironmentCloner(
    private val filesDir: File,
    private val backend: EnvironmentBackend,
    private val exporter: EnvironmentExporter,
    private val termux: TermuxInstaller,
    private val scope: CoroutineScope,
    private val sessions: ImportSessionGuard,
    private val startService: () -> Unit,
    private val displayNameOf: (LinuxEnvironment) -> String,
    private val copyPluginScope: (Long, Long) -> Unit,
    private val setupRootfs: (File, LinuxEnvironment) -> Unit,
    private val freeSpace: () -> Long = { filesDir.usableSpace },
    // On the device this walks with Os.stat; unit tests swap in the JVM stat, which Os.stat is not.
    private val measureBytes: (File) -> Long = ::directorySizeBytes,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    /** Where one source environment's clone stands; terminal states stay until the next clone. */
    private val _states = MutableStateFlow<Map<Long, CloneJob>>(emptyMap())
    val states: StateFlow<Map<Long, CloneJob>> = _states

    private val _activeJobs = MutableStateFlow(0)
    val activeJobs: StateFlow<Int> = _activeJobs

    private class CloneHandle {
        /** The new environment's id once its record exists; the backends' guards read it. */
        @Volatile var environmentId: Long? = null
        @Volatile var cancelled = false
        val packHandle = EnvironmentExporter.JobHandle()
        @Volatile var unpackJob: Job? = null
        val done = CompletableDeferred<Unit>()
    }

    private val jobs = ConcurrentHashMap<Long, CloneHandle>()

    /** Bumped by [cancelAll] so a batch stops queueing clones after the running one ends. */
    private val cancelAllEpoch = AtomicLong()

    private fun setState(id: Long, job: CloneJob) {
        _states.update { it + (id to job) }
    }

    /**
     * Whether [environment] can be cloned — literally the check [EnvironmentExporter.canExport]
     * runs, so the interface's clone entry appears exactly where export's does.
     */
    suspend fun canClone(environment: LinuxEnvironment): Boolean =
        exporter.canExport(environment, displayNameOf(environment))

    /** Clones one environment; the batch bar drives [cloneAll] for its selection. */
    suspend fun clone(environment: LinuxEnvironment, name: String? = null): EnvironmentClone =
        cloneOne(environment, name)

    /**
     * Clones [environments] one at a time, in order; the results align with the input.
     * Environments already cloning are reported [EnvironmentClone.Outcome.Cancelled], and
     * [cancelAll] turns everything not yet started into the same verdict.
     */
    suspend fun cloneAll(environments: List<LinuxEnvironment>): List<EnvironmentClone> {
        val epoch = cancelAllEpoch.get()
        val results = mutableListOf<EnvironmentClone>()
        for (env in environments.distinctBy { it.id }) {
            if (cancelAllEpoch.get() != epoch) {
                results += EnvironmentClone(env.id, null, EnvironmentClone.Outcome.Cancelled)
            } else {
                results += cloneOne(env)
            }
        }
        return results
    }

    /** Cancels [sourceId]'s running clone; the job removes the partial environment itself. */
    fun cancel(sourceId: Long) {
        val handle = jobs[sourceId] ?: return
        handle.cancelled = true
        // The flag and the process read must move with pumpPlan's launch hand-off
        // under one monitor, like the exporter's own cancel.
        synchronized(handle.packHandle) {
            handle.packHandle.cancelled = true
            handle.packHandle.process?.destroy()
        }
        handle.unpackJob?.cancel()
    }

    /** Whether a clone touches [id] — as the source being read or the environment being written. */
    fun cloningEnvironment(id: Long): Boolean =
        jobs.any { (src, handle) ->
            !handle.done.isCompleted && (src == id || handle.environmentId == id)
        }

    /** Cancels [id] whichever side of a running clone it sits on — delete calls this first. */
    fun cancelClone(id: Long) {
        jobs.filter { (src, handle) -> src == id || handle.environmentId == id }
            .keys.toList()
            .forEach(::cancel)
    }

    /** Cancels every running clone — the batch bar's cancel for the whole selection. */
    fun cancelAll() {
        cancelAllEpoch.incrementAndGet()
        jobs.keys.toList().forEach(::cancel)
    }

    /** Environment ids (the sources) with a clone still running; the install service's
     *  timeout cancels them all. */
    fun activeIds(): List<Long> = jobs.filterValues { !it.done.isCompleted }.keys.toList()

    /**
     * Deletes clone staging a killed process left under filesDir/clone. Clone jobs never
     * survive the process, so every directory found here is residue; a live job's own
     * staging stays because its id is still claimed.
     */
    fun resumeInterrupted() {
        scope.launch(dispatcher) { sweepCloneResidue() }
    }

    private fun sweepCloneResidue() {
        val root = File(filesDir, "clone")
        root.listFiles()?.filter { it.isDirectory }?.forEach { dir ->
            val id = dir.name.toLongOrNull()
            val claimed = id != null && jobs.values.any {
                it.environmentId == id && !it.done.isCompleted
            }
            if (!claimed) deleteTree(dir.toPath())
        }
    }

    private suspend fun cloneOne(
        env: LinuxEnvironment,
        requestedName: String? = null,
    ): EnvironmentClone {
        val srcId = env.id
        val source = backend.snapshot.value.environments.find { it.id == srcId }
            ?: return EnvironmentClone(srcId, null, EnvironmentClone.Outcome.Unsupported)
        if (!source.runtime.exportable) {
            return EnvironmentClone(srcId, null, EnvironmentClone.Outcome.Unsupported)
        }
        if (source.status == EnvironmentStatus.Running ||
            source.status == EnvironmentStatus.Starting ||
            sessions.liveEnvironmentIds().contains(srcId)
        ) {
            return EnvironmentClone(srcId, null, EnvironmentClone.Outcome.NeedsStop)
        }
        // The check and the registration are one step, like the exporter's: a second
        // clone of the same environment is refused instead of packing the tree twice.
        val handle = CloneHandle()
        if (jobs.putIfAbsent(srcId, handle) != null) {
            return EnvironmentClone(srcId, null, EnvironmentClone.Outcome.Cancelled)
        }
        _activeJobs.update { it + 1 }
        startService()
        try {
            return withContext(dispatcher) { cloneSteps(source, handle, requestedName) }
        } finally {
            jobs.remove(srcId, handle)
            handle.done.complete(Unit)
            _activeJobs.update { it - 1 }
        }
    }

    private suspend fun cloneSteps(
        source: LinuxEnvironment,
        handle: CloneHandle,
        requestedName: String?,
    ): EnvironmentClone {
        val srcId = source.id
        val displayName = displayNameOf(source)
        // canExport is the clone's feasibility check — the same plan export would run,
        // so a runtime that cannot pack refuses here exactly like an export would.
        if (!exporter.canExport(source, displayName)) {
            setState(srcId, CloneJob.Failed(CloneJob.Reason.Unsupported))
            return EnvironmentClone(srcId, null, EnvironmentClone.Outcome.Unsupported)
        }
        // The space check uses the source's own size estimate — the same walk the
        // details page reports — before a single byte is packed.
        val estimate = cloneSizeEstimate(source)
        val available = freeSpace()
        if (estimate > available) {
            setState(
                srcId,
                CloneJob.Failed(
                    CloneJob.Reason.Space,
                    detail = "need $estimate bytes, have $available",
                ),
            )
            return EnvironmentClone(srcId, null, EnvironmentClone.Outcome.NoSpace)
        }
        val newId = backend.cloneEnvironment(source, cloneName(displayName, requestedName))
            ?: run {
                setState(srcId, CloneJob.Failed(CloneJob.Reason.Io, detail = "source record is gone"))
                return EnvironmentClone(srcId, null, EnvironmentClone.Outcome.IoFailed)
            }
        handle.environmentId = newId
        return try {
            pipeClone(source, newId, estimate, displayName, handle)
        } catch (e: CancellationException) {
            cleanupClone(newId)
            // A cancelled caller propagates; our own cancel — which kills the pipe's
            // children, not this coroutine — lands here as a normal Cancelled verdict.
            if (!coroutineContext.isActive) throw e
            setState(srcId, CloneJob.Failed(CloneJob.Reason.Cancelled))
            EnvironmentClone(srcId, null, EnvironmentClone.Outcome.Cancelled)
        } catch (e: Exception) {
            Log.w(TAG, "clone of environment $srcId failed", e)
            cleanupClone(newId)
            setState(srcId, CloneJob.Failed(CloneJob.Reason.Io, detail = e.message))
            EnvironmentClone(srcId, null, EnvironmentClone.Outcome.IoFailed)
        }
    }

    /**
     * The pipe itself: [EnvironmentExporter.packStream] writes the compressed export
     * stream into one end while [RootfsUnpack.unpackStream] reads the other into the
     * new environment's staging tree under filesDir/clone. Both run as children of this
     * coroutine, so a caller's cancellation reaches them through structured concurrency
     * and [cancel] reaches them through the handle.
     */
    private suspend fun pipeClone(
        source: LinuxEnvironment,
        newId: Long,
        estimate: Long,
        displayName: String,
        handle: CloneHandle,
    ): EnvironmentClone = coroutineScope {
        val srcId = source.id
        val cloneDir = File(filesDir, "clone/$newId")
        val termuxEnv = source.runtime == RuntimeKind.Termux
        val staging = File(cloneDir, if (termuxEnv) "import" else "rootfs")
        val envDir = File(filesDir, "environments/$newId")
        val finalRoot = if (termuxEnv) termuxFilesDir(filesDir, newId) else File(envDir, "rootfs")
        val unpackSource = if (termuxEnv) {
            termuxCloneSource(srcId, estimate)
        } else {
            distroCloneSource(source, estimate)
        }
        val pipeIn = PipedInputStream(CLONE_PIPE_BYTES)
        val pipeOut = PipedOutputStream(pipeIn)
        val packJob = async(dispatcher) {
            ExportGate.begin(srcId)
            try {
                exporter.packStream(
                    environment = source,
                    displayName = displayName,
                    out = pipeOut,
                    handle = handle.packHandle,
                    stderrLog = File(filesDir, "clone-$srcId.log"),
                )
            } finally {
                ExportGate.end(srcId)
                try {
                    pipeOut.close()
                } catch (_: IOException) {
                }
            }
        }
        val unpackJob = async(dispatcher) {
            RootfsUnpack.unpackStream(
                stream = pipeIn,
                staging = staging,
                finalRoot = finalRoot,
                source = unpackSource,
                ownershipFile = if (termuxEnv) null else File(envDir, ChrootOwnership.MANIFEST_NAME),
                onBytes = { written -> setState(srcId, CloneJob.Running(newId, written, estimate)) },
                guestRoot = if (termuxEnv) TERMUX_FILES else "/",
            )
        }
        handle.unpackJob = unpackJob
        val unpackResult = unpackJob.await()
        if (unpackResult is RootfsUnpack.Result.Failure &&
            unpackResult.kind in UNPACK_TERMINAL_KINDS
        ) {
            // The archive itself was refused; the packer's remaining stream has no
            // reader, so it is killed rather than left writing into a closed pipe.
            handle.packHandle.process?.destroy()
        }
        val packResult = packJob.await()
        val failure = cloneFailure(packResult, unpackResult)
        if (failure != null) {
            cleanupClone(newId)
            setState(srcId, failure.job)
            return@coroutineScope EnvironmentClone(srcId, null, failure.outcome)
        }
        try {
            placeCloneFiles(source, newId, staging, termuxEnv)
        } catch (e: Exception) {
            cleanupClone(newId)
            setState(srcId, CloneJob.Failed(CloneJob.Reason.Io, detail = e.message))
            return@coroutineScope EnvironmentClone(srcId, null, EnvironmentClone.Outcome.IoFailed)
        } finally {
            deleteTree(cloneDir.toPath())
        }
        copyPluginScope(srcId, newId)
        setState(srcId, CloneJob.Done)
        EnvironmentClone(srcId, newId, EnvironmentClone.Outcome.Cloned)
    }

    /** The verdict both sides of the pipe reached, or null when the files may be placed. */
    private fun cloneFailure(
        pack: ExportJob,
        unpack: RootfsUnpack.Result,
    ): CloneFailure? = when {
        // Our own cancel is the only Cancelled source; it wins over stream noise.
        pack is ExportJob.Failed && pack.reason == ExportJob.Reason.Cancelled ->
            CloneFailure(CloneJob.Failed(CloneJob.Reason.Cancelled), EnvironmentClone.Outcome.Cancelled)
        unpack is RootfsUnpack.Result.Failure && unpack.kind in UNPACK_TERMINAL_KINDS ->
            unpackFailure(unpack).let { CloneFailure(it, outcomeOf(it)) }
        pack is ExportJob.Failed ->
            packFailure(pack).let { CloneFailure(it, outcomeOf(it)) }
        unpack is RootfsUnpack.Result.Failure ->
            unpackFailure(unpack).let { CloneFailure(it, outcomeOf(it)) }
        unpack is RootfsUnpack.Result.Success && pack is ExportJob.Done -> null
        else -> CloneFailure(
            CloneJob.Failed(
                CloneJob.Reason.Io,
                detail = "unexpected pack=${pack::class.simpleName} unpack=${unpack::class.simpleName}",
            ),
            EnvironmentClone.Outcome.IoFailed,
        )
    }

    private class CloneFailure(val job: CloneJob.Failed, val outcome: EnvironmentClone.Outcome)

    private fun packFailure(pack: ExportJob.Failed): CloneJob.Failed = CloneJob.Failed(
        reason = when (pack.reason) {
            ExportJob.Reason.Unsupported -> CloneJob.Reason.Unsupported
            ExportJob.Reason.Cancelled -> CloneJob.Reason.Cancelled
            ExportJob.Reason.Pack -> CloneJob.Reason.Pack
            ExportJob.Reason.Io -> CloneJob.Reason.Io
        },
        exitCode = pack.exitCode,
        detail = pack.detail,
    )

    private fun unpackFailure(failure: RootfsUnpack.Result.Failure): CloneJob.Failed {
        val reason = when (failure.kind) {
            UnpackFailure.Unsupported -> CloneJob.Reason.Unsupported
            UnpackFailure.NoSpace -> CloneJob.Reason.Space
            else -> CloneJob.Reason.Unpack
        }
        val detail = buildString {
            append(failure.kind.name.lowercase())
            failure.entry?.let { append(" entry=$it") }
            failure.message?.let { append(" $it") }
        }
        return CloneJob.Failed(reason, detail = detail)
    }

    private fun outcomeOf(failure: CloneJob.Failed): EnvironmentClone.Outcome = when (failure.reason) {
        CloneJob.Reason.Unsupported -> EnvironmentClone.Outcome.Unsupported
        CloneJob.Reason.Space -> EnvironmentClone.Outcome.NoSpace
        CloneJob.Reason.Cancelled -> EnvironmentClone.Outcome.Cancelled
        else -> EnvironmentClone.Outcome.IoFailed
    }

    /**
     * Moves the unpacked staging tree into the new environment's directory and marks it
     * installed the way the installers do: a distro rootfs lands whole with its setup
     * files and ready marker; a Termux prefix lands as usr/+home/ and the restored
     * marker skips the bootstrap's second stage.
     */
    private fun placeCloneFiles(
        source: LinuxEnvironment,
        newId: Long,
        staging: File,
        termuxEnv: Boolean,
    ) {
        val envDir = File(filesDir, "environments/$newId")
        if (termuxEnv) {
            val usr = File(staging, "usr")
            val home = File(staging, "home")
            if (!usr.isDirectory || !home.isDirectory) {
                throw IOException("termux clone unpack produced no usr/ or home/")
            }
            termuxFilesDir(filesDir, newId).mkdirs()
            Files.move(usr.toPath(), termuxPrefixDir(filesDir, newId).toPath())
            Files.move(home.toPath(), termuxHomeDir(filesDir, newId).toPath())
            termuxCacheDir(filesDir, newId).mkdirs()
            termux.markRestored(newId)
        } else {
            val rootfs = File(envDir, "rootfs")
            envDir.mkdirs()
            Files.move(staging.toPath(), rootfs.toPath())
            if (!rootfsPlausible(rootfs)) {
                throw IOException("cloned rootfs has no shell or init binary")
            }
            setupRootfs(rootfs, source.copy(id = newId))
            if (!writeStateMarker(envDir, rootfsReadyMarker(filesDir, newId).name)) {
                throw IOException("could not write the rootfs-ready marker")
            }
        }
    }

    /**
     * Removes everything a failed or cancelled clone produced: the staging tree under
     * filesDir/clone, the environment directory and the record — through the backend's
     * own delete so session bookkeeping stays its business. Runs under NonCancellable:
     * the cleanup must finish even when the clone's coroutine was cancelled.
     */
    private suspend fun cleanupClone(newId: Long) {
        withContext(NonCancellable) {
            deleteTree(File(filesDir, "clone/$newId").toPath())
            deleteTree(File(filesDir, "environments/$newId").toPath())
            if (!backend.delete(newId)) {
                Log.w(TAG, "clone cleanup could not delete environment $newId")
            }
        }
    }

    /**
     * The bytes the clone will write, estimated by the same walk the environment's
     * storage row reports: the packed tops only — a Termux env's usr/+home/, a distro
     * env's rootfs. Blocking IO; callers run it on [dispatcher].
     */
    private fun cloneSizeEstimate(source: LinuxEnvironment): Long = when (source.runtime) {
        // usr/ and home/ are the tops the Termux export packs; tcache and the installer's
        // own termux/ directory never leave the source.
        RuntimeKind.Termux -> measureBytes(termuxPrefixDir(filesDir, source.id)) +
            measureBytes(termuxHomeDir(filesDir, source.id))
        RuntimeKind.PRoot, RuntimeKind.ChrootNg, RuntimeKind.Chroot, RuntimeKind.Plugin ->
            measureBytes(environmentRootfsDir(filesDir, source))
        RuntimeKind.Avf -> 0L
    }

    /**
     * The new environment's name: the requested name or the source's display name through
     * the same duplicate rule environment creation uses — free as-is, else "name (2)",
     * "name (3)", …
     */
    private fun cloneName(displayName: String, requestedName: String?): String {
        val base = requestedName?.plainText()?.trim()?.ifBlank { null } ?: displayName.plainText()
        val taken = backend.snapshot.value.environments
            .map { displayNameOf(it).plainText() }
            .toSet()
        if (base !in taken) return base
        return generateSequence(2) { it + 1 }
            .map { "$base ($it)" }
            .first { it !in taken }
    }

    /** The unpack-side description of the stream a distro clone pipes through. */
    private fun distroCloneSource(source: LinuxEnvironment, estimate: Long): RootfsSource =
        RootfsSource(
            itemId = "env-clone",
            url = "clone://${source.id}",
            sha256 = "",
            size = 0,
            chunkSize = null,
            chunkSha256 = emptyList(),
            format = "zerotermux-rootfs",
            compression = "zst",
            distribution = source.rootfs?.distribution.orEmpty(),
            release = source.rootfs?.release.orEmpty(),
            installedSize = estimate,
        )

    /** The unpack-side description of the stream a Termux clone pipes through. */
    private fun termuxCloneSource(sourceId: Long, estimate: Long): RootfsSource =
        RootfsSource(
            itemId = "env-clone",
            url = "clone://$sourceId",
            sha256 = "",
            size = 0,
            chunkSize = null,
            chunkSha256 = emptyList(),
            format = "zerotermux-backup",
            compression = "zst",
            distribution = "termux",
            release = "",
            installedSize = estimate,
            entryPrefix = TERMUX_FILES_ENTRY_PREFIX,
        )

    private companion object {
        const val TAG = "EnvClone"

        /** The pipe's buffer; the unpacker pulls compressed chunks through it. */
        const val CLONE_PIPE_BYTES = 256 * 1024

        /**
         * Unpack verdicts that refuse the archive deterministically — once one lands the
         * packer's remaining stream has no reader, so the packer is killed outright.
         * Malformed and Io stay out: they usually mean the pack side died first, whose
         * own verdict then carries the detail.
         */
        val UNPACK_TERMINAL_KINDS = setOf(
            UnpackFailure.Unsupported,
            UnpackFailure.Unsafe,
            UnpackFailure.NoSpace,
            UnpackFailure.TooLarge,
        )
    }
}

/**
 * The process-wide [EnvironmentCloner]: the batch bar and details page drive clones, and
 * [RootfsInstallService] keeps the process alive while one runs — they must share this
 * one instance. [current] is the non-creating read the backends' guards use, so a
 * backend built without the cloner never pulls the whole graph into existence.
 */
internal object EnvironmentClones {
    private const val TAG = "EnvClone"

    @Volatile
    private var instance: EnvironmentCloner? = null

    val current: EnvironmentCloner?
        get() = instance

    fun cloner(context: Context): EnvironmentCloner = instance ?: synchronized(this) {
        instance ?: create(context.applicationContext).also { instance = it }
    }

    private fun create(app: Context): EnvironmentCloner {
        val plugins = PluginHosts.store(app)
        return EnvironmentCloner(
            filesDir = app.filesDir,
            backend = EnvironmentListing.backend(app),
            exporter = EnvironmentExports.exporter(app),
            termux = TermuxInstalls.installer(app),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            sessions = RealSessions.host(app),
            startService = {
                try {
                    ContextCompat.startForegroundService(
                        app,
                        Intent(app, RootfsInstallService::class.java),
                    )
                } catch (e: IllegalStateException) {
                    Log.w(TAG, "clone service start refused", e)
                }
            },
            displayNameOf = { env ->
                env.customName ?: app.getString(env.distribution.label)
            },
            // A plugin scoped to the source joins the clone's scope too; plugins with no
            // scope apply everywhere already and need nothing.
            copyPluginScope = { src, dst ->
                plugins.plugins.value.forEach { plugin ->
                    val scope = plugin.environments ?: return@forEach
                    if (src in scope) plugins.setScope(plugin.id, scope + dst)
                }
            },
            setupRootfs = { rootfs, env ->
                RootfsSetup.configure(
                    rootfs,
                    userName = AndroidGroups.userName(),
                    groups = AndroidGroups.groups(),
                    archLinux = env.distribution == Distribution.Arch,
                )
            },
        )
    }
}
