package dev.zerotermux.environment.data

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import dev.zerotermux.download.DownloadChunks
import dev.zerotermux.download.DownloadRequest
import dev.zerotermux.download.DownloadResult
import dev.zerotermux.download.DownloadSite
import dev.zerotermux.download.DownloadUrl
import dev.zerotermux.download.NetworkState
import dev.zerotermux.download.data.NetworkMonitor
import dev.zerotermux.download.data.SegmentedDownloader
import dev.zerotermux.download.parseDownloadUrl
import dev.zerotermux.environment.EnvironmentFailure
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RootfsInstall
import dev.zerotermux.environment.RootfsSource
import dev.zerotermux.runtime.data.RootfsSetup
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Downloads and installs the rootfs a catalog environment points at, following
 * doc/runtime.md: the archive is fetched through [SegmentedDownloader] (resumable `.part`
 * files, per-block and whole-file SHA-256), unpacked by [RootfsUnpack] into a staging
 * directory that only becomes the environment's rootfs through a rename, and finished by
 * [RootfsSetup]. Progress, pause on lost network, failure and retry reuse the environment
 * card's states through [RootfsInstall].
 *
 * Downloads outlive the creation screen: [startService] raises the foreground service that
 * keeps the process alive, and [states] is what both the creation screen and the environment
 * snapshot read. A failed or interrupted run resumes where it stopped — the downloader keeps
 * its `.part` file and a finished archive is unpacked again without re-downloading.
 */
internal class RootfsInstaller(
    private val filesDir: File,
    private val scope: CoroutineScope,
    private val networkState: StateFlow<NetworkState>?,
    private val fetch: suspend (RootfsSource, File, (Long, Long) -> Unit) -> DownloadResult,
    private val unpack: suspend (File, File, RootfsSource, (Long) -> Unit) -> RootfsUnpack.Result,
    private val setup: (File) -> Unit,
    private val startService: () -> Unit,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val offlinePauseLimitMs: Long = OFFLINE_INSTALL_LIMIT_MS,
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
    }

    /** Whether the environment's rootfs is on disk and configured; sessions may only attach then. */
    fun installed(environment: LinuxEnvironment): Boolean = rootfsReady(environment.id)

    /** The install state to show for [id]; Installed when the rootfs is ready regardless. */
    fun stateOf(id: Long): RootfsInstall =
        _states.value[id] ?: if (rootfsReady(id)) RootfsInstall.Installed else RootfsInstall.Idle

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

    /** Drops a recorded failure so the environment reads idle again; the marker file stays put. */
    fun reset(id: Long) {
        _states.update { it - id }
    }

    /**
     * Picks up installs the process left behind: an environment whose rootfs was never
     * finished resumes unless a deterministic failure (bad archive, unsupported format) was
     * recorded — those wait for the user to retry explicitly.
     */
    fun autoResume(environment: LinuxEnvironment) {
        val source = environment.rootfs ?: return
        if (rootfsReady(environment.id)) {
            setState(environment.id, RootfsInstall.Installed)
            return
        }
        if (failureMarker(environment.id).exists()) return
        install(environment)
    }

    private fun setState(id: Long, state: RootfsInstall) {
        _states.update { it + (id to state) }
    }

    private fun envDir(id: Long) = File(filesDir, "environments/$id")
    private fun rootfsDir(id: Long) = File(envDir(id), "rootfs")
    private fun downloadDir(id: Long) = File(envDir(id), "download")
    private fun stagingDir(id: Long) = File(envDir(id), "rootfs.tmp")
    private fun archiveFile(id: Long) = File(downloadDir(id), "rootfs")
    private fun failureMarker(id: Long) = File(envDir(id), ".install-failed")

    /** Written only after setup ran; "installed" means the rootfs dir and this marker. */
    private fun rootfsReady(id: Long) =
        rootfsDir(id).isDirectory && rootfsReadyMarker(filesDir, id).isFile

    private suspend fun runInstall(environment: LinuxEnvironment, source: RootfsSource) {
        val id = environment.id
        try {
            setState(id, installSteps(environment, source))
        } catch (e: CancellationException) {
            setState(id, RootfsInstall.Idle)
            throw e
        } catch (e: Exception) {
            // Logging must never keep the cleanup below from running.
            runCatching { Log.w(TAG, "rootfs install failed for environment $id", e) }
            val phase = (_states.value[id] as? RootfsInstall.Installing)?.phase
                ?: RootfsInstall.Phase.Download
            // Whatever the run left in staging is not resumable state; the next try starts
            // clean. It goes first so the state never shows Failed while residue remains.
            deleteTree(stagingDir(id))
            setState(id, RootfsInstall.Failed(EnvironmentFailure.Install.Files, phase))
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
        // A manual retry clears the deterministic-failure marker.
        runCatching { failureMarker(id).delete() }

        if (!rootfsReady(id)) {
            if (!rootfs.isDirectory) {
                if (!archive.isFile) {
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
                            deleteTree(downloadDir(id))
                            return fail(id, EnvironmentFailure.Install.Verify, RootfsInstall.Phase.Download, deterministic = true)
                        }
                        is DownloadResult.InsufficientSpace ->
                            return fail(id, EnvironmentFailure.Install.Space, RootfsInstall.Phase.Download)
                        is DownloadResult.Cancelled -> return RootfsInstall.Idle
                        else -> return fail(id, EnvironmentFailure.Install.Download, RootfsInstall.Phase.Download)
                    }
                }
                // envDir may not exist yet, so the space check runs on the files partition itself.
                if (filesDir.usableSpace < source.installedSize) {
                    return fail(id, EnvironmentFailure.Install.Space, RootfsInstall.Phase.Unpack)
                }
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
                deleteTree(staging)
                val unpacked = unpack(archive, staging, source) { bytes ->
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
                    deleteTree(staging)
                }
                when (unpacked) {
                    is RootfsUnpack.Result.Success -> Unit
                    RootfsUnpack.Result.NoSpace -> return fail(id, EnvironmentFailure.Install.Space, RootfsInstall.Phase.Unpack)
                    // Unsupported, Unsafe and Failed all mean this archive cannot become a rootfs.
                    else -> return fail(
                        id, EnvironmentFailure.Install.Files, RootfsInstall.Phase.Unpack, deterministic = true,
                    )
                }
                checkActive()
                deleteTree(rootfs)
                try {
                    Files.move(staging.toPath(), rootfs.toPath())
                } catch (e: Exception) {
                    deleteTree(staging)
                    return fail(
                        id, EnvironmentFailure.Install.Files, RootfsInstall.Phase.Unpack, deterministic = true,
                    )
                }
            }
            // The rootfs directory exists but its ready marker does not: setup never finished
            // (the process died mid-setup, or the install predates the marker). Setup rewrites
            // its files, so running it again on a half-configured tree is safe.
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
                setup(rootfs)
            } catch (e: Exception) {
                return fail(
                    id, EnvironmentFailure.Install.Files, RootfsInstall.Phase.Setup, deterministic = true,
                )
            }
            checkActive()
            // The archive and any resume state are no longer needed once the rootfs is complete.
            deleteTree(downloadDir(id))
            deleteTree(staging)
            // The marker lands last: it is what "installed" means, so a kill anywhere above
            // resumes at the missing step instead of reporting a half-configured rootfs.
            runCatching { rootfsReadyMarker(filesDir, id).apply { parentFile?.mkdirs() }.writeText("") }
        }
        return RootfsInstall.Installed
    }

    private fun fail(
        id: Long,
        reason: EnvironmentFailure.Install,
        phase: RootfsInstall.Phase,
        deterministic: Boolean = false,
    ): RootfsInstall {
        val state = RootfsInstall.Failed(reason, phase)
        // The marker lands before the state does: once Failed is visible, auto-resume already
        // knows not to retry on its own. envDir may not exist yet when the download itself
        // failed before creating it.
        if (deterministic) {
            runCatching {
                failureMarker(id).apply { parentFile?.mkdirs() }.writeText("")
            }
        }
        setState(id, state)
        return state
    }

    private fun deleteTree(dir: File) {
        if (!dir.exists()) return
        dir.walkBottomUp().forEach { file ->
            // Never follow links out of the tree; everything under envDir is ours to remove.
            runCatching { if (file.isDirectory && !Files.isSymbolicLink(file.toPath())) {
                file.delete()
            } else {
                Files.deleteIfExists(file.toPath())
            } }
        }
    }
}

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
 * site so [SegmentedDownloader] can split across them; an absolute URL pins one site. The
 * url shape comes from [parseDownloadUrl], the same definition catalog parsing validates
 * against, so an accepted catalog url can never fail here.
 */
internal fun rootfsRequest(url: String, sites: List<DownloadSite>): Pair<List<DownloadSite>, String>? =
    when (val parsed = parseDownloadUrl(url)) {
        is DownloadUrl.Absolute -> listOf(parsed.site) to parsed.path
        is DownloadUrl.SitePath -> sites to parsed.path
        null -> null
    }

/**
 * Fetches the catalog archive into [target]: the size and checksums come from the catalog
 * entry itself (no probing needed), then [SegmentedDownloader] does the verified, resumable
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
    val downloader = SegmentedDownloader(
        sites = siteList,
        networkState = networkState,
    )
    val chunks = source.chunkSize?.let { DownloadChunks(chunkSize = it, sha256 = source.chunkSha256) }
    val session = downloader.download(
        DownloadRequest(path = path, sha256 = source.sha256, size = source.size, chunks = chunks),
        target,
    )
    return coroutineScope {
        val progress = launch {
            session.progress.collect { onProgress(it.downloadedBytes, it.totalBytes) }
        }
        try {
            session.await()
        } catch (e: CancellationException) {
            session.cancel()
            // Let the workers drain before the install reports itself stopped, so nothing
            // keeps writing after a delete has removed the download directory.
            runCatching { withContext(NonCancellable) { session.await() } }
            throw e
        } finally {
            progress.cancel()
        }
    }
}

private const val TAG = "RootfsInstaller"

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
                    source, target, DownloadSite.ALL, monitor.state, onProgress,
                ).also { result ->
                    if (result !is DownloadResult.Success) {
                        runCatching { Log.w(TAG, "rootfs fetch failed: $result") }
                    }
                }
            },
            unpack = { archive, staging, source, onBytes ->
                RootfsUnpack.unpack(archive, staging, source, onBytes = onBytes)
            },
            setup = { RootfsSetup.configure(it) },
            startService = {
                try {
                    ContextCompat.startForegroundService(
                        app,
                        Intent(app, RootfsInstallService::class.java),
                    )
                } catch (e: IllegalStateException) {
                    // A background start is refused on Android 12+; the install still runs
                    // and the service comes up on the next foreground trigger.
                    Log.w(TAG, "install service start refused", e)
                }
            },
        )
    }
}
