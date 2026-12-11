package dev.zerotermux.environment.data

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import dev.zerotermux.common.deleteTree
import dev.zerotermux.download.DownloadChunks
import dev.zerotermux.download.DownloadRequest
import dev.zerotermux.download.DownloadResult
import dev.zerotermux.download.DownloadSite
import dev.zerotermux.download.NetworkState
import dev.zerotermux.download.data.NetworkMonitor
import dev.zerotermux.download.data.fetchDownload
import dev.zerotermux.download.data.resolveDownloadTarget
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentFailure
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RootfsInstall
import dev.zerotermux.environment.RootfsSource
import dev.zerotermux.environment.UnpackFailure
import dev.zerotermux.runtime.data.RootfsSetup
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Downloads and installs the rootfs a catalog environment points at, following
 * doc/runtime.md: the archive is fetched through the shared downloader (resumable `.part`
 * files, per-block and whole-file SHA-256), unpacked by [RootfsUnpack] into a staging
 * directory that only becomes the environment's rootfs through a rename, and finished by
 * [RootfsSetup]. Progress, pause on lost network, failure and retry reuse the environment
 * card's states through [RootfsInstall].
 *
 * Downloads outlive the creation screen: [startService] raises the foreground service that
 * keeps the process alive, and [states] is what both the creation screen and the environment
 * snapshot read. A run that fails is recorded on disk and stays failed across restarts until
 * [install] is called explicitly; a run killed mid-install leaves only the in-progress marker,
 * reads as [RootfsInstall.Interrupted] and is resumed by the backend's resumeInstalls on a
 * normal launch. A retry resumes where it stopped because the downloader keeps its `.part`
 * file and a finished archive is unpacked again without re-downloading.
 */
internal class RootfsInstaller(
    private val filesDir: File,
    private val scope: CoroutineScope,
    private val networkState: StateFlow<NetworkState>?,
    private val fetch: suspend (RootfsSource, File, (Long, Long) -> Unit) -> DownloadResult,
    private val unpack: suspend (File, File, File, RootfsSource, File?, (Long) -> Unit) -> RootfsUnpack.Result,
    private val setup: (File, LinuxEnvironment) -> Unit,
    private val startService: () -> Unit,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val offlinePauseLimitMs: Long = OFFLINE_INSTALL_LIMIT_MS,
    private val stalledDownloadLimitMs: Long = STALLED_DOWNLOAD_LIMIT_MS,
) {

    /** Install position per environment id; environments without an entry are not installing. */
    private val _states = MutableStateFlow<Map<Long, RootfsInstall>>(emptyMap())
    val states: StateFlow<Map<Long, RootfsInstall>> = _states

    /**
     * Running install jobs, counted separately from [states]: a job exists from the moment
     * [install] launches it, before the first Installing state is published, which is what the
     * foreground service keys its start/stop decision on.
     */
    private val _activeJobs = MutableStateFlow(0)
    val activeJobs: StateFlow<Int> = _activeJobs

    private val jobs = ConcurrentHashMap<Long, Job>()

    init {
        // A download parked on a dead network would hold the foreground service open
        // indefinitely; past the limit the install stops and keeps its partial file.
        watchOfflineInstallLimit(networkState, scope, offlinePauseLimitMs) {
            activeIds()
                .filter { (_states.value[it] as? RootfsInstall.Installing)?.phase == RootfsInstall.Phase.Download }
                .forEach(::cancel)
        }
        // A half-connected network still reports available while every packet dies, so
        // the offline watcher never fires; a download whose byte count does not move for
        // the stall limit is stopped the same way — resumable, partial file kept. The
        // phase is re-read at fire time: a timer armed on Download must not cancel an
        // install that has since moved on to Unpack.
        watchStalledDownloads(_states, scope, stalledDownloadLimitMs) { id ->
            if ((_states.value[id] as? RootfsInstall.Installing)?.phase == RootfsInstall.Phase.Download) {
                cancel(id)
            }
        }
    }

    /** Whether the environment's rootfs is on disk and configured; sessions may only attach then. */
    fun installed(environment: LinuxEnvironment): Boolean = rootfsReady(environment.id)

    /**
     * The install state to show for [id]; Installed when the rootfs is ready regardless. With
     * no live job the answer comes from what the last process left on disk: a recorded failure
     * reads as [RootfsInstall.Failed] and an interrupted run as [RootfsInstall.Interrupted],
     * so a restart never turns a broken install back into "not installed yet".
     */
    fun stateOf(id: Long): RootfsInstall =
        _states.value[id] ?: persistedState(id)

    /**
     * Starts (or resumes) the install; a no-op while one is already running or the rootfs is
     * already ready. Raises the foreground service first so the download survives the app
     * going to the background.
     */
    fun install(environment: LinuxEnvironment) {
        val source = environment.rootfs ?: return
        // The check and the registration must be one step: two callers racing here would
        // otherwise both pass the check and fetch the archive twice.
        val job = synchronized(jobs) {
            if (jobs[environment.id]?.isActive == true) return
            if (rootfsReady(environment.id)) {
                setState(environment.id, RootfsInstall.Installed)
                return
            }
            _activeJobs.update { it + 1 }
            startService()
            scope.launch(dispatcher) { runInstall(environment, source) }
                .also { jobs[environment.id] = it }
        }
        // invokeOnCompletion — not a finally inside the coroutine — because a job cancelled
        // before its first dispatch never runs its body, and the count must still balance.
        job.invokeOnCompletion {
            jobs.remove(environment.id, job)
            _activeJobs.update { it - 1 }
        }
    }

    /** Environment ids whose install job is still running. */
    fun activeIds(): Set<Long> = jobs.filterValues { it.isActive }.keys

    /** Signals [id]'s running install to stop; the partial download stays for a later resume. */
    fun cancel(id: Long) {
        jobs[id]?.cancel()
    }

    /** [cancel] plus a wait for the install coroutine — and its download — to fully stop. */
    suspend fun cancelAndWait(id: Long) {
        val job = jobs[id] ?: return
        job.cancel()
        job.join()
    }

    /** Drops a recorded failure or interruption so the environment reads idle again. */
    fun reset(id: Long) {
        _states.update { it - id }
        // Deleting or repairing the environment ends its claim on a picked backup copy.
        PickedBackups.releaseDistro(filesDir, id)
        runCatching {
            failureMarker(id).delete()
            installingMarker(id).delete()
        }
    }

    private fun setState(id: Long, state: RootfsInstall) {
        _states.update { it + (id to state) }
    }

    private fun envDir(id: Long) = File(filesDir, "environments/$id")
    private fun rootfsDir(id: Long) = File(envDir(id), "rootfs")
    private fun downloadDir(id: Long) = File(envDir(id), "download")
    private fun stagingDir(id: Long) = File(envDir(id), "rootfs.tmp")
    private fun archiveFile(id: Long) = installArchiveFile(filesDir, id)
    private fun failureMarker(id: Long) = File(envDir(id), ".install-failed")
    private fun installingMarker(id: Long) = File(envDir(id), ".installing")
    private fun ownershipFile(id: Long) = File(envDir(id), ChrootOwnership.MANIFEST_NAME)

    /** Written only after setup ran; "installed" means the rootfs dir, setup files and this marker. */
    private fun rootfsReady(id: Long) =
        rootfsConfigured(rootfsDir(id)) && rootfsReadyMarker(filesDir, id).isFile

    /**
     * The install state a fresh process derives from the environment directory alone: the
     * ready marker wins, then a recorded failure (`reason:phase:kind` in `.install-failed`),
     * then an interrupted run (`.installing` left behind by a kill mid-install), else
     * nothing ran.
     */
    private fun persistedState(id: Long): RootfsInstall {
        if (rootfsReady(id)) return RootfsInstall.Installed
        readFailure(id)?.let { return it }
        readInterrupted(id)?.let { return it }
        return RootfsInstall.Idle
    }

    /**
     * `.install-failed` always carries three fields — reason, phase and the unpack kind,
     * empty when the failure never reached the unpacker. Anything else is not a marker
     * this build wrote, so it reads as no record and the install waits for a retry.
     */
    private fun readFailure(id: Long): RootfsInstall.Failed? {
        val marker = failureMarker(id)
        if (!marker.isFile) return null
        val parts = runCatching { marker.readText().trim() }.getOrNull()?.split(':') ?: return null
        if (parts.size != 3) return null
        val reason = EnvironmentFailure.Install.entries.firstOrNull { it.name == parts[0] }
            ?: return null
        val phase = RootfsInstall.Phase.entries.firstOrNull { it.name == parts[1] }
            ?: return null
        val unpackFailure = parts[2].takeIf { it.isNotEmpty() }?.let { name ->
            UnpackFailure.entries.firstOrNull { it.name == name } ?: return null
        }
        return RootfsInstall.Failed(reason, phase, unpackFailure)
    }

    /** `.installing` survives only when the process died mid-install; the phase is its content. */
    private fun readInterrupted(id: Long): RootfsInstall.Interrupted? {
        val marker = installingMarker(id)
        if (!marker.isFile) return null
        val phase = runCatching { marker.readText().trim() }.getOrNull()
        val parsed = RootfsInstall.Phase.entries.firstOrNull { it.name == phase }
            ?: RootfsInstall.Phase.Download
        return RootfsInstall.Interrupted(parsed)
    }

    private fun markPhase(id: Long, phase: RootfsInstall.Phase) {
        runCatching {
            installingMarker(id).apply { parentFile?.mkdirs() }.writeText(phase.name)
        }
    }

    private fun clearPhase(id: Long) {
        runCatching { installingMarker(id).delete() }
    }

    private suspend fun runInstall(environment: LinuxEnvironment, source: RootfsSource) {
        val id = environment.id
        // A backup import's picked copy is claimed inside the job, not in install(): a job
        // cancelled before its first dispatch never runs this and can never leak a claim —
        // installSteps releases it at staging time or when nothing will read the copy, and
        // a retry re-claims the same path. Until then the environment record is what keeps
        // the copy alive against PickedBackups.sweep.
        if (source.url.startsWith(LOCAL_FILE_PREFIX)) {
            PickedBackups.claimDistro(id, File(source.url.removePrefix(LOCAL_FILE_PREFIX)))
        }
        try {
            val result = installSteps(environment, source)
            setState(id, result)
            // Installed and Idle (a cancelled download) both mean no install is in
            // progress; a Failed result recorded its own markers inside fail().
            if (result !is RootfsInstall.Failed) clearPhase(id)
        } catch (e: CancellationException) {
            clearPhase(id)
            setState(id, RootfsInstall.Idle)
            throw e
        } catch (e: Exception) {
            // Logging must never keep the cleanup below from running.
            logWarn("rootfs install failed for environment $id", e)
            val phase = (_states.value[id] as? RootfsInstall.Installing)?.phase
                ?: RootfsInstall.Phase.Download
            // Whatever the run left in staging is not resumable state; the next try starts
            // clean. It goes first so the state never shows Failed while residue remains.
            deleteTree(stagingDir(id).toPath())
            fail(id, EnvironmentFailure.Install.Files, phase)
        }
    }

    private suspend fun installSteps(environment: LinuxEnvironment, source: RootfsSource): RootfsInstall {
        val id = environment.id
        val context = coroutineContext
        fun checkActive() {
            if (!context.isActive) throw CancellationException()
        }
        val rootfs = environmentRootfsDir(filesDir, environment)
        val archive = archiveFile(id)
        val staging = stagingDir(id)
        // A retry clears the recorded failure before the new run writes its own markers.
        runCatching { failureMarker(id).delete() }
        // A previous delete that died after renaming rootfs away leaves rootfs.deleting;
        // clear it so a re-install does not carry dead files alongside the fresh rootfs.
        deleteTree(File(envDir(id), DELETING_ROOTFS_NAME).toPath())

        if (!rootfsReady(id)) {
            // The in-progress marker names the phase a kill would leave behind; it is
            // rewritten as the install advances and removed when the run ends.
            markPhase(id, RootfsInstall.Phase.Download)
            val localImport = source.url.startsWith(LOCAL_FILE_PREFIX)
            if (!rootfs.isDirectory) {
                if (!archive.isFile) {
                    // A backup import points its source at a local file:// URL: the archive is
                    // already on the device, so it is moved or copied into the download slot
                    // instead of fetched — every later step (unpack, setup, marker, cleanup)
                    // is shared.
                    if (localImport) {
                        val staged = stageLocalArchive(id, source, archive)
                        // The download slot carries the bytes from here on, so the picked
                        // copy is released whether staging worked or not.
                        PickedBackups.releaseDistro(filesDir, id)
                        if (!staged) {
                            // A missing or mismatched local archive is a file problem, not
                            // a download one.
                            return fail(id, EnvironmentFailure.Install.Files, RootfsInstall.Phase.Download)
                        }
                    } else {
                        if (networkState?.value?.available == false) {
                            return fail(id, EnvironmentFailure.Install.NoNetwork, RootfsInstall.Phase.Download)
                        }
                        setState(id, RootfsInstall.Installing(RootfsInstall.Phase.Download, 0, source.size))
                        val result = fetch(source, archive) { downloaded, total ->
                            checkActive()
                            setState(
                                id,
                                RootfsInstall.Installing(RootfsInstall.Phase.Download, downloaded, total),
                            )
                        }
                        checkActive()
                        when (result) {
                            is DownloadResult.Success -> Unit
                            is DownloadResult.ChecksumMismatch -> {
                                // The archive on disk cannot be trusted; drop it and its resume state.
                                deleteTree(downloadDir(id).toPath())
                                return fail(id, EnvironmentFailure.Install.Verify, RootfsInstall.Phase.Download)
                            }
                            is DownloadResult.InsufficientSpace ->
                                return fail(id, EnvironmentFailure.Install.Space, RootfsInstall.Phase.Download)
                            is DownloadResult.Cancelled -> return RootfsInstall.Idle
                            else -> return fail(id, EnvironmentFailure.Install.Download, RootfsInstall.Phase.Download)
                        }
                    }
                } else if (localImport) {
                    // An earlier attempt already put the archive in the download slot.
                    PickedBackups.releaseDistro(filesDir, id)
                }
                // envDir may not exist yet, so the space check runs on the files partition itself.
                if (filesDir.usableSpace < source.installedSize) {
                    return fail(id, EnvironmentFailure.Install.Space, RootfsInstall.Phase.Unpack)
                }
                markPhase(id, RootfsInstall.Phase.Unpack)
                setState(
                    id,
                    RootfsInstall.Installing(
                        RootfsInstall.Phase.Unpack,
                        downloadedBytes = source.size,
                        totalBytes = source.size,
                        unpackedTotal = source.installedSize,
                    ),
                )
                checkActive()
                deleteTree(staging.toPath())
                val unpacked = unpack(archive, staging, rootfs, source, ownershipFile(id)) { bytes ->
                    checkActive()
                    setState(
                        id,
                        RootfsInstall.Installing(
                            RootfsInstall.Phase.Unpack,
                            downloadedBytes = source.size,
                            totalBytes = source.size,
                            unpackedBytes = bytes,
                            unpackedTotal = source.installedSize,
                        ),
                    )
                }
                if (unpacked !is RootfsUnpack.Result.Success) {
                    // A failed unpack leaves no resumable state; the next try starts clean.
                    deleteTree(staging.toPath())
                }
                when (unpacked) {
                    is RootfsUnpack.Result.Success -> Unit
                    is RootfsUnpack.Result.Failure -> {
                        // Every unpack verdict is logged with its kind, the member that
                        // caused it and the rule that refused it; this is the only place
                        // the archive path is still known.
                        logWarn(
                            "rootfs unpack failed for environment $id: kind=${unpacked.kind} " +
                                "entry=${unpacked.entry} message=${unpacked.message}",
                        )
                        return fail(
                            id,
                            if (unpacked.kind == UnpackFailure.NoSpace) {
                                EnvironmentFailure.Install.Space
                            } else {
                                EnvironmentFailure.Install.Files
                            },
                            RootfsInstall.Phase.Unpack,
                            unpackFailure = unpacked.kind,
                        )
                    }
                }
                checkActive()
                deleteTree(rootfs.toPath())
                try {
                    Files.move(staging.toPath(), rootfs.toPath())
                } catch (e: Exception) {
                    logWarn("could not move the unpacked rootfs into place for environment $id", e)
                    deleteTree(staging.toPath())
                    return fail(
                        id, EnvironmentFailure.Install.Files, RootfsInstall.Phase.Unpack,
                    )
                }
            } else if (localImport) {
                // The rootfs is already unpacked and only setup remains; nothing reads the
                // picked copy anymore.
                PickedBackups.releaseDistro(filesDir, id)
            }
            // The rootfs directory exists but its ready marker does not: setup never finished
            // (the process died mid-setup, or the install predates the marker). Setup rewrites
            // its files, so running it again on a half-configured tree is safe.
            markPhase(id, RootfsInstall.Phase.Setup)
            setState(
                id,
                RootfsInstall.Installing(
                    RootfsInstall.Phase.Setup,
                    downloadedBytes = source.size,
                    totalBytes = source.size,
                    unpackedBytes = source.installedSize,
                    unpackedTotal = source.installedSize,
                ),
            )
            try {
                setup(rootfs, environment)
            } catch (e: Exception) {
                logWarn("rootfs setup failed for environment $id", e)
                return fail(
                    id, EnvironmentFailure.Install.Files, RootfsInstall.Phase.Setup,
                )
            }
            checkActive()
            // The archive and any resume state are no longer needed once the rootfs is complete.
            deleteTree(downloadDir(id).toPath())
            deleteTree(staging.toPath())
            // The marker lands last: it is what "installed" means, so a kill anywhere above
            // resumes at the missing step instead of reporting a half-configured rootfs. A
            // marker that cannot be written is a failed install, not an installed one —
            // swallowing it would show Ready for files environmentFilesPresent rejects.
            if (!writeStateMarker(envDir(id), rootfsReadyMarker(filesDir, id).name)) {
                return fail(id, EnvironmentFailure.Install.Files, RootfsInstall.Phase.Setup)
            }
        }
        return RootfsInstall.Installed
    }

    private fun fail(
        id: Long,
        reason: EnvironmentFailure.Install,
        phase: RootfsInstall.Phase,
        unpackFailure: UnpackFailure? = null,
    ): RootfsInstall {
        val state = RootfsInstall.Failed(reason, phase, unpackFailure)
        // The markers land before the state does: once Failed is visible, stateOf already
        // reports it — including to a process that restarts before the next install. The
        // phase marker goes so a later interrupted run cannot be mistaken for this failure.
        // envDir may not exist yet when the download itself failed before creating it.
        runCatching {
            installingMarker(id).delete()
            failureMarker(id).apply { parentFile?.mkdirs() }
                .writeText("${reason.name}:$phase:${unpackFailure?.name.orEmpty()}")
        }
        setState(id, state)
        return state
    }

    /**
     * A backup import's archive is already a file on the device: the picked copy moves
     * into the download slot when this install holds its only claim — same filesystem,
     * so a large backup is never held twice while it unpacks — and is copied when a
     * Termux restore or another install still reads the original path. Either way the
     * rest of the pipeline — space check, unpack, setup, marker — runs unchanged, and a
     * retry still finds the archive in the slot.
     */
    private fun stageLocalArchive(id: Long, source: RootfsSource, archive: File): Boolean {
        val local = File(source.url.removePrefix(LOCAL_FILE_PREFIX))
        if (!local.isFile) {
            logWarn("local archive for environment $id is missing")
            return false
        }
        if (local.length() != source.size) {
            logWarn(
                "local archive for environment $id has unexpected size: " +
                    "${local.length()} != ${source.size}",
            )
            return false
        }
        archive.parentFile?.mkdirs()
        if (PickedBackups.distroIsSoleClaimant(id, local)) {
            if (local.renameTo(archive)) return true
            logWarn("could not move the picked archive into the download slot for environment $id")
            return false
        }
        return try {
            local.copyTo(archive, overwrite = true)
            val copied = archive.length() == source.size
            if (!copied) {
                logWarn("copied archive for environment $id failed its size check")
            }
            copied
        } catch (e: IOException) {
            logWarn("could not copy the picked archive for environment $id", e)
            false
        }
    }
}

/**
 * RootfsSource.url prefix for an archive that is already a local file (backup imports). The
 * file is an app-owned copy under filesDir — see [PickedBackups] for who claims and deletes it.
 */
internal const val LOCAL_FILE_PREFIX = "file://"

/** The slot a fetched or staged archive occupies until unpacking moves it into the rootfs. */
internal fun installArchiveFile(filesDir: File, id: Long): File =
    File(filesDir, "environments/$id/download/rootfs")

internal const val DELETING_ROOTFS_NAME = "rootfs.deleting"

/**
 * Checks whether [rootfs] has the files [RootfsSetup.configure] writes as real regular files
 * (not the distro image's dangling symlinks). Environments left by 1.0.0-ep.1 where setup
 * never finished — even if `.rootfs-ready` landed — fail this check and read incomplete.
 */
internal fun rootfsConfigured(rootfs: File): Boolean {
    if (!rootfs.isDirectory) return false
    return ROOTFS_SETUP_FILES.all { rel ->
        val path = File(rootfs, rel).toPath()
        !Files.isSymbolicLink(path) && Files.isRegularFile(path)
    }
}

private val ROOTFS_SETUP_FILES = listOf("etc/resolv.conf", "etc/hosts")

/**
 * The file [RootfsInstaller] writes once setup has run. Its presence — together with the
 * rootfs directory — is what "installed" means: [SessionLaunch.environmentFilesPresent] and
 * the installer itself both gate on it, so a rootfs killed mid-setup is never mistaken for a
 * finished install.
 */
internal fun rootfsReadyMarker(filesDir: File, id: Long): File =
    File(filesDir, "environments/$id/.rootfs-ready")

/**
 * The request [source.url] describes: a site-relative path is fetched from every configured
 * site so the downloader can split across them; an absolute URL pins one site. The url
 * shape is the shared [resolveDownloadTarget] rule, the same definition catalog parsing
 * validates against, so an accepted catalog url can never fail here.
 */
internal fun rootfsRequest(url: String, sites: List<DownloadSite>): Pair<List<DownloadSite>, String>? =
    resolveDownloadTarget(url, sites)

/**
 * Fetches the catalog archive into [target]: the size and checksums come from the catalog
 * entry itself (no probing needed), then the shared downloader does the verified, resumable
 * fetch. [onProgress] gets (downloaded, total) byte counts.
 */
internal suspend fun fetchRootfsArchive(
    source: RootfsSource,
    target: File,
    sites: List<DownloadSite>,
    networkState: StateFlow<NetworkState>?,
    onProgress: (Long, Long) -> Unit,
): DownloadResult {
    val (siteList, path) = rootfsRequest(source.url, sites)
        ?: return DownloadResult.IoError("bad catalog url: ${source.url}")
    if (siteList.isEmpty()) return DownloadResult.IoError("no download sites configured")
    val chunks = source.chunkSize?.let { DownloadChunks(chunkSize = it, sha256 = source.chunkSha256) }
    return fetchDownload(
        sites = siteList,
        request = DownloadRequest(path = path, sha256 = source.sha256, size = source.size, chunks = chunks),
        target = target,
        networkState = networkState,
        onProgress = onProgress,
    )
}

private const val TAG = "RootfsInstaller"

private fun logWarn(message: String, error: Throwable? = null) {
    if (error == null) Log.w(TAG, message) else Log.w(TAG, message, error)
}

/**
 * The process-wide [RootfsInstaller]: the environment backend drives installs, the creation
 * screen watches [RootfsInstaller.states] and [RootfsInstallService] only keeps the process
 * foreground while one runs — they must all share this one instance.
 */
internal object RootfsInstalls {
    @Volatile
    private var instance: RootfsInstaller? = null

    fun installer(context: Context): RootfsInstaller = instance ?: synchronized(this) {
        instance ?: create(context.applicationContext).also { instance = it }
    }

    private fun create(app: Context): RootfsInstaller {
        val monitor = NetworkMonitor(app)
        return RootfsInstaller(
            filesDir = app.filesDir,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            networkState = monitor.state,
            fetch = { source, target, onProgress ->
                fetchRootfsArchive(
                    source, target, DownloadSite.all(app), monitor.state, onProgress,
                ).also { result ->
                    if (result !is DownloadResult.Success) {
                        logWarn("rootfs fetch failed: $result")
                    }
                }
            },
            unpack = { archive, staging, finalRoot, source, ownershipFile, onBytes ->
                // A zerotermux-backup catalog item needs its embedded-distro prefix resolved
                // from the archive itself before the unpacker can pick the subtree.
                val resolved = if (source.format == "zerotermux-backup" && source.entryPrefix == null) {
                    val prefix = BackupProbe.embeddedRootfsPrefix(archive, source.compression)
                    if (prefix == null) {
                        RootfsUnpack.Result.Failure(
                            UnpackFailure.Unsupported,
                            message = "backup archive has no embedded rootfs",
                        )
                    } else {
                        RootfsUnpack.unpack(
                            archive, staging, finalRoot, source.copy(entryPrefix = prefix),
                            ownershipFile = ownershipFile, onBytes = onBytes,
                        )
                    }
                } else {
                    RootfsUnpack.unpack(
                        archive, staging, finalRoot, source,
                        ownershipFile = ownershipFile, onBytes = onBytes,
                    )
                }
                resolved
            },
            setup = { rootfs, environment ->
                RootfsSetup.configure(
                    rootfs,
                    userName = AndroidGroups.userName(),
                    groups = AndroidGroups.groups(),
                    archLinux = environment.distribution == Distribution.Arch,
                )
            },
            startService = {
                try {
                    ContextCompat.startForegroundService(
                        app,
                        Intent(app, RootfsInstallService::class.java),
                    )
                } catch (e: IllegalStateException) {
                    // A background start is refused on Android 12+; the install still runs
                    // and the service comes up on the next foreground trigger.
                    logWarn("install service start refused", e)
                }
            },
        )
    }
}
