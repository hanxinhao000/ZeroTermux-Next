package dev.zerotermux.environment.data

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import dev.zerotermux.download.DownloadRequest
import dev.zerotermux.download.DownloadResult
import dev.zerotermux.download.DownloadSite
import dev.zerotermux.download.DownloadUrl
import dev.zerotermux.download.NetworkState
import dev.zerotermux.download.data.NetworkMonitor
import dev.zerotermux.download.data.SegmentedDownloader
import dev.zerotermux.download.parseDownloadUrl
import dev.zerotermux.environment.EnvironmentFailure
import dev.zerotermux.runtime.RuntimePaths
import dev.zerotermux.runtime.TERMUX_PREFIX
import dev.zerotermux.runtime.data.ProotLaunch
import dev.zerotermux.runtime.data.TermuxBootstrap
import dev.zerotermux.runtime.data.runtimePaths
import dev.zerotermux.runtime.data.termuxAbi
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Downloads and installs the official Termux bootstrap for the [abi] this device runs,
 * following doc/runtime.md: the pinned release comes from the bundled registry asset (never
 * from the download-site configuration, which may not even be set), the archive is fetched
 * through [SegmentedDownloader], verified against the pinned SHA-256, unpacked by
 * [TermuxBootstrap.install] and finished by the package's own second-stage script run inside
 * the new prefix.
 *
 * [state] is what the environment card reflects: Installing while work runs, Installed once
 * the prefix and the second stage are done, Failed with the reason otherwise. A failed run
 * is recorded on disk and stays failed across restarts until [install] is called explicitly;
 * a run killed mid-install leaves only the in-progress marker, reads as [State.Interrupted]
 * and is resumed by the backend's resumeInstalls on a normal launch. A retry resumes where
 * it stopped — the downloader keeps its `.part` file and the second stage is tracked by a
 * marker, so calling [install] again only redoes what is missing.
 */
internal class TermuxInstaller(
    private val filesDir: File,
    private val scope: CoroutineScope,
    private val release: () -> TermuxBootstrap.Release?,
    private val abi: String?,
    private val networkState: StateFlow<NetworkState>?,
    private val fetch: suspend (TermuxBootstrap.Archive, File, (Long, Long) -> Unit) -> DownloadResult,
    private val secondStage: suspend () -> Boolean,
    private val startService: () -> Unit = {},
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val offlinePauseLimitMs: Long = OFFLINE_INSTALL_LIMIT_MS,
) {

    /** The install's position; the environment snapshot maps it onto Starting/Ready/Failed. */
    sealed interface State {
        /** Nothing is running; the prefix may or may not be installed yet. */
        data object Idle : State

        data class Installing(val phase: Phase, val downloadedBytes: Long, val totalBytes: Long) : State

        /** The prefix is unpacked and the second stage has run. */
        data object Installed : State

        /**
         * The last process died mid-install: `.installing` is on disk without
         * `.install-failed`. Nothing is running, but the partial state resumes where it
         * stopped — a normal launch picks it up again while repair mode leaves it waiting.
         */
        data class Interrupted(val phase: Phase) : State

        data class Failed(val reason: EnvironmentFailure.Install) : State
    }

    enum class Phase { Download, Install, SecondStage }

    private val _state = MutableStateFlow(initialState())
    val state: StateFlow<State> = _state

    /**
     * Running install jobs, counted separately from [state]: a job exists from the moment
     * [install] launches it, before the first Installing state is published, which is what the
     * foreground service keys its start/stop decision on.
     */
    private val _activeJobs = MutableStateFlow(0)
    val activeJobs: StateFlow<Int> = _activeJobs

    @Volatile
    private var job: Job? = null

    init {
        // A download parked on a dead network would hold the foreground service open
        // indefinitely; past the limit the install stops and keeps its partial file.
        watchOfflineInstallLimit(networkState, scope, offlinePauseLimitMs) {
            if ((_state.value as? State.Installing)?.phase == Phase.Download) cancel()
        }
    }

    /** Whether the prefix exists on disk; sessions may only attach a real process then. */
    fun installed(): Boolean = prefixDir().isDirectory

    /**
     * Starts (or resumes) the install; a no-op while one is already running or the prefix is
     * fully installed. Raises the foreground service first so the download survives the app
     * going to the background.
     */
    fun install() {
        // The check and the assignment must be one step or two callers both start a job.
        val newJob = synchronized(this) {
            if (job?.isActive == true) return
            // The prefix binds expect these directories before the first launch; creating them
            // ahead of the prefix — and on every attempt — also repairs installs that were
            // killed between the prefix rename and their creation.
            File(filesDir, "home").mkdirs()
            File(filesDir, "tcache").mkdirs()
            if (_state.value is State.Installed) return
            _activeJobs.update { it + 1 }
            startService()
            scope.launch(dispatcher) { runInstall() }
                .also { job = it }
        }
        // invokeOnCompletion — not a finally inside the coroutine — because a job cancelled
        // before its first dispatch never runs its body, and the count must still balance.
        newJob.invokeOnCompletion {
            if (job === newJob) job = null
            _activeJobs.update { it - 1 }
        }
    }

    /**
     * The prefix now holds a restored backup rather than the bootstrap: it is already fully
     * configured, so the second-stage marker is written and the state reads Installed —
     * install() then never downloads or reconfigures it.
     */
    fun markRestored() {
        release()?.version?.let { version ->
            runCatching {
                markerFile().apply { parentFile?.mkdirs() }.writeText(version)
            }
        }
        clearPhase()
        runCatching { failureMarker().delete() }
        _state.value = State.Installed
    }

    /** Signals the running install to stop; the partial download stays for a later resume. */
    fun cancel() {
        job?.cancel()
    }

    /** [cancel] plus a wait for the install coroutine — and its download — to fully stop. */
    suspend fun cancelAndWait() {
        val current = job ?: return
        current.cancel()
        current.join()
    }

    /**
     * The state a fresh process derives from the files alone: a finished prefix and second
     * stage read Installed; a recorded failure (`reason` in `.install-failed`) reads Failed;
     * an interrupted run (`.installing` left behind by a kill) reads Interrupted; anything
     * else is Idle and install() finishes what is missing.
     */
    private fun initialState(): State = when {
        installed() && secondStageDone(release()?.version) -> State.Installed
        else -> readFailure() ?: interruptedOrIdle()
    }

    private fun readFailure(): State.Failed? {
        val marker = failureMarker()
        if (!marker.isFile) return null
        val name = runCatching { marker.readText().trim() }.getOrNull()
        val reason = EnvironmentFailure.Install.entries.firstOrNull { it.name == name }
            ?: EnvironmentFailure.Install.Files
        return State.Failed(reason)
    }

    private fun interruptedOrIdle(): State {
        val marker = installingMarker()
        if (!marker.isFile) return State.Idle
        val phase = runCatching { marker.readText().trim() }.getOrNull()
        val parsed = Phase.entries.firstOrNull { it.name == phase } ?: Phase.Download
        return State.Interrupted(parsed)
    }

    private fun markPhase(phase: Phase) {
        runCatching {
            installingMarker().apply { parentFile?.mkdirs() }.writeText(phase.name)
        }
    }

    private fun clearPhase() {
        runCatching { installingMarker().delete() }
    }

    private fun fail(reason: EnvironmentFailure.Install): State.Failed {
        // The markers land before the state does, like the rootfs installer's: once Failed
        // is visible, a restarted process reports it too.
        runCatching {
            installingMarker().delete()
            failureMarker().apply { parentFile?.mkdirs() }.writeText(reason.name)
        }
        return State.Failed(reason)
    }

    private suspend fun runInstall() {
        try {
            val result = installSteps()
            _state.value = result
            if (result !is State.Failed) {
                clearPhase()
                runCatching { failureMarker().delete() }
            }
        } catch (e: CancellationException) {
            // A cancelled install reads as nothing running; its partial files stay for resume.
            clearPhase()
            _state.value = State.Idle
            throw e
        } catch (e: Exception) {
            // Logging must never keep the failure state from being recorded.
            runCatching { Log.w(TAG, "termux install failed", e) }
            _state.value = fail(EnvironmentFailure.Install.Files)
        }
    }

    private suspend fun installSteps(): State {
        val context = coroutineContext
        fun checkActive() {
            if (!context.isActive) throw CancellationException()
        }
        // A retry clears the recorded failure before the new run writes its own markers.
        runCatching { failureMarker().delete() }
        val release = release()
        val archive = abi?.let { release?.archives?.get(it) }
        if (release == null || archive == null) return fail(EnvironmentFailure.Install.Files)

        if (!installed()) {
            if (networkState?.value?.available == false) {
                return fail(EnvironmentFailure.Install.NoNetwork)
            }
            markPhase(Phase.Download)
            _state.value = State.Installing(Phase.Download, 0, 0)
            val result = fetch(archive, zipFile()) { downloaded, total ->
                checkActive()
                _state.value = State.Installing(Phase.Download, downloaded, total)
            }
            checkActive()
            when (result) {
                is DownloadResult.Success -> Unit
                is DownloadResult.ChecksumMismatch ->
                    return fail(EnvironmentFailure.Install.Verify)
                is DownloadResult.InsufficientSpace ->
                    return fail(EnvironmentFailure.Install.Space)
                else -> return fail(EnvironmentFailure.Install.Download)
            }
            markPhase(Phase.Install)
            _state.value = State.Installing(Phase.Install, 0, 0)
            when (val install = TermuxBootstrap.install(zipFile(), prefixDir(), stagingDir())) {
                TermuxBootstrap.Result.Success -> Unit
                is TermuxBootstrap.Result.ChecksumMismatch ->
                    return fail(EnvironmentFailure.Install.Verify)
                is TermuxBootstrap.Result.InsufficientSpace ->
                    return fail(EnvironmentFailure.Install.Space)
                else -> return fail(EnvironmentFailure.Install.Files)
            }
            checkActive()
            // The unpacked prefix is what sessions need; the archive itself is not kept.
            runCatching { zipFile().delete() }
            runCatching {
                File(zipFile().parentFile, zipFile().name + ".part").delete()
                File(zipFile().parentFile, zipFile().name + ".part.json").delete()
            }
        }

        if (!secondStageDone(release.version)) {
            markPhase(Phase.SecondStage)
            _state.value = State.Installing(Phase.SecondStage, 0, 0)
            if (!secondStage()) return fail(EnvironmentFailure.Install.Files)
            runCatching { markerFile().writeText(release.version) }
        }
        return State.Installed
    }

    private fun prefixDir() = termuxPrefixDir(filesDir)
    private fun stagingDir() = File(filesDir, "usr.bootstrap")
    private fun downloadDir() = File(filesDir, "termux")
    private fun zipFile() = File(downloadDir(), "bootstrap-$abi.zip")
    private fun markerFile() = File(downloadDir(), "second-stage.done")
    private fun failureMarker() = File(downloadDir(), ".install-failed")
    private fun installingMarker() = File(downloadDir(), ".installing")

    private fun secondStageDone(version: String?): Boolean =
        version != null && runCatching { markerFile().readText() }.getOrNull() == version
}

/**
 * Fetches one pinned archive into [target]: learns the size with a one-byte Range probe
 * (the registry carries no sizes), then lets [SegmentedDownloader] do the verified,
 * resumable fetch. [onProgress] gets (downloaded, total) byte counts.
 */
internal suspend fun fetchBootstrapArchive(
    archive: TermuxBootstrap.Archive,
    target: File,
    networkState: StateFlow<NetworkState>?,
    allowInsecureHttp: Boolean,
    onProgress: (Long, Long) -> Unit,
): DownloadResult {
    var probeError: String? = null
    val size = remoteSize(archive.url, allowInsecureHttp) { probeError = it }
        ?: return DownloadResult.IoError(
            "cannot determine archive size" + (probeError?.let { ": $it" } ?: ""),
        )
    val (site, path) = bootstrapRequest(archive.url)
        ?: return DownloadResult.IoError("bad archive URL: ${archive.url}")
    val downloader = SegmentedDownloader(
        sites = listOf(site),
        allowInsecureHttp = allowInsecureHttp,
        networkState = networkState,
    )
    val session = downloader.download(
        DownloadRequest(path = path, sha256 = archive.sha256, size = size),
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

/**
 * Splits an absolute archive URL into the site root and request path that
 * [SegmentedDownloader] joins back into the same URL; null for anything that is not
 * `scheme://authority/path`. The split is the shared [parseDownloadUrl], so bootstrap
 * archives and catalog urls follow the same rules.
 */
internal fun bootstrapRequest(url: String): Pair<DownloadSite, String>? =
    (parseDownloadUrl(url) as? DownloadUrl.Absolute)?.let { it.site to it.path }

/**
 * The archive's total size from a `Range: bytes=0-0` probe: 206 answers carry it in
 * Content-Range, a plain 200 falls back to Content-Length. Null when the server gives
 * neither or the scheme is not allowed.
 */
private suspend fun remoteSize(
    url: String,
    allowInsecureHttp: Boolean,
    onError: (String) -> Unit = {},
): Long? =
    withContext(Dispatchers.IO) {
        if (!allowInsecureHttp && !url.startsWith("https://", ignoreCase = true)) {
            onError("scheme not allowed")
            return@withContext null
        }
        val conn = try {
            (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 10_000
                setRequestProperty("Range", "bytes=0-0")
            }
        } catch (e: Exception) {
            onError(e.message ?: e.javaClass.simpleName)
            return@withContext null
        }
        try {
            when (conn.responseCode) {
                206 -> conn.getHeaderField("Content-Range")?.let(::contentRangeTotal)
                200 -> conn.getHeaderField("Content-Length")?.toLongOrNull()
                else -> null
            }?.takeIf { it > 0 } ?: run {
                onError("unexpected response ${conn.responseCode}")
                null
            }
        } catch (e: Exception) {
            onError(e.message ?: e.javaClass.simpleName)
            null
        } finally {
            runCatching { conn.disconnect() }
        }
    }

/** "bytes 0-0/12345" -> 12345; a missing or non-numeric total gives null. */
private fun contentRangeTotal(header: String): Long? =
    header.substringAfterLast('/', "").toLongOrNull()

/**
 * Runs the bootstrap's second-stage script inside the fresh prefix through PRoot, the same
 * launch the sessions use. The script finishes the package database setup (postinst hooks),
 * so a non-zero exit or a timeout fails the install. Output is discarded: it is package
 * manager noise, and an undrained pipe could stall the script.
 */
private suspend fun runTermuxSecondStage(paths: RuntimePaths): Boolean {
    val shell = termuxShell(File(paths.filesDir))
    val script = "$TERMUX_PREFIX/" + TermuxBootstrap.SECOND_STAGE_SCRIPT
    val spec = ProotLaunch.termuxLaunch(paths, shell, listOf(script))
    return withContext(Dispatchers.IO) {
        val process = try {
            ProcessBuilder(listOf(spec.executable) + spec.arguments).apply {
                // Match the pty spawn: the child gets exactly LaunchSpec.environment, nothing inherited.
                environment().clear()
                environment().putAll(spec.environment)
                directory(File(spec.workingDirectory))
                // Android's ProcessBuilder has no Redirect.DISCARD; /dev/null plays that role.
                val devNull = ProcessBuilder.Redirect.to(File("/dev/null"))
                redirectOutput(devNull)
                redirectError(devNull)
            }.start()
        } catch (e: IOException) {
            return@withContext false
        }
        try {
            awaitSecondStage(process)
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
                runCatching { process.waitFor(10, TimeUnit.SECONDS) }
            }
        }
    }
}

/**
 * Polls [process] until it exits or the timeout hits, killing it on timeout. [delay] keeps
 * the wait cancellable: a cancelled install destroys the script instead of holding the job
 * until the full timeout.
 */
private suspend fun awaitSecondStage(process: Process): Boolean {
    val deadline = System.currentTimeMillis() + SECOND_STAGE_TIMEOUT_MS
    while (true) {
        if (process.waitFor(SECOND_STAGE_POLL_MS, TimeUnit.MILLISECONDS)) {
            return process.exitValue() == 0
        }
        if (System.currentTimeMillis() >= deadline) {
            process.destroyForcibly()
            process.waitFor(10, TimeUnit.SECONDS)
            return false
        }
        delay(SECOND_STAGE_POLL_MS)
    }
}

private const val SECOND_STAGE_TIMEOUT_MS = 240_000L
private const val SECOND_STAGE_POLL_MS = 200L
private const val TAG = "TermuxInstaller"

/** The unpacked Termux prefix inside the app's files directory. */
internal fun termuxPrefixDir(filesDir: File): File = File(filesDir, "usr")

/**
 * The process-wide [TermuxInstaller]: the environment backend drives it and
 * [RootfsInstallService] watches [TermuxInstaller.activeJobs] — they must share this one
 * instance, so a second one can never double-start an install or miss the service count.
 */
internal object TermuxInstalls {
    @Volatile
    private var instance: TermuxInstaller? = null

    fun installer(context: Context): TermuxInstaller = instance ?: synchronized(this) {
        instance ?: create(context.applicationContext).also { instance = it }
    }

    private fun create(app: Context): TermuxInstaller {
        val monitor = NetworkMonitor(app)
        val paths = runtimePaths(app)
        return TermuxInstaller(
            filesDir = app.filesDir,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            release = { TermuxBootstrap.load(app.assets) },
            abi = termuxAbi(Build.SUPPORTED_ABIS.toList()),
            networkState = monitor.state,
            fetch = { archive, target, onProgress ->
                fetchBootstrapArchive(archive, target, monitor.state, allowInsecureHttp = false, onProgress)
                    .also { result ->
                        if (result !is DownloadResult.Success) {
                            runCatching { Log.w(TAG, "bootstrap fetch failed: $result") }
                        }
                    }
            },
            secondStage = { runTermuxSecondStage(paths) },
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
