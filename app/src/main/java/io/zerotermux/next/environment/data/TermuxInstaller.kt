package io.zerotermux.next.environment.data

import android.content.Context
import android.os.Build
import android.util.Log
import io.zerotermux.next.download.DownloadRequest
import io.zerotermux.next.download.DownloadResult
import io.zerotermux.next.download.DownloadSite
import io.zerotermux.next.download.NetworkState
import io.zerotermux.next.download.data.NetworkMonitor
import io.zerotermux.next.download.data.SegmentedDownloader
import io.zerotermux.next.environment.EnvironmentFailure
import io.zerotermux.next.runtime.RuntimePaths
import io.zerotermux.next.runtime.data.ProotLaunch
import io.zerotermux.next.runtime.data.TermuxBootstrap
import io.zerotermux.next.runtime.data.runtimePaths
import io.zerotermux.next.runtime.data.termuxAbi
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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
 * the prefix and the second stage are done, Failed with the reason otherwise. A failed or
 * interrupted run resumes where it stopped — the downloader keeps its `.part` file and the
 * second stage is tracked by a marker, so calling [install] again only redoes what is missing.
 */
internal class TermuxInstaller(
    private val filesDir: File,
    private val scope: CoroutineScope,
    private val release: () -> TermuxBootstrap.Release?,
    private val abi: String?,
    private val networkState: StateFlow<NetworkState>?,
    private val fetch: suspend (TermuxBootstrap.Archive, File, (Long, Long) -> Unit) -> DownloadResult,
    private val secondStage: suspend () -> Boolean,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

    /** The install's position; the environment snapshot maps it onto Starting/Ready/Failed. */
    sealed interface State {
        /** Nothing is running; the prefix may or may not be installed yet. */
        data object Idle : State

        data class Installing(val phase: Phase, val downloadedBytes: Long, val totalBytes: Long) : State

        /** The prefix is unpacked and the second stage has run. */
        data object Installed : State

        data class Failed(val reason: EnvironmentFailure.Install) : State
    }

    enum class Phase { Download, Install, SecondStage }

    private val _state = MutableStateFlow(initialState())
    val state: StateFlow<State> = _state
    private var job: Job? = null

    /** Whether the prefix exists on disk; sessions may only attach a real process then. */
    fun installed(): Boolean = prefixDir().isDirectory

    /** Starts (or resumes) the install; a no-op while one is already running. */
    fun install() {
        if (job?.isActive == true) return
        job = scope.launch(dispatcher) { runInstall() }
    }

    private fun initialState(): State = when {
        !installed() -> State.Idle
        secondStageDone(release()?.version) -> State.Installed
        else -> State.Idle
    }

    private suspend fun runInstall() {
        _state.value = try {
            installSteps()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "termux install failed", e)
            State.Failed(EnvironmentFailure.Install.Files)
        }
    }

    private suspend fun installSteps(): State {
        val release = release()
        val archive = abi?.let { release?.archives?.get(it) }
        if (release == null || archive == null) return State.Failed(EnvironmentFailure.Install.Files)

        if (!installed()) {
            if (networkState?.value?.available == false) {
                return State.Failed(EnvironmentFailure.Install.NoNetwork)
            }
            _state.value = State.Installing(Phase.Download, 0, 0)
            val result = fetch(archive, zipFile()) { downloaded, total ->
                _state.value = State.Installing(Phase.Download, downloaded, total)
            }
            when (result) {
                is DownloadResult.Success -> Unit
                is DownloadResult.ChecksumMismatch ->
                    return State.Failed(EnvironmentFailure.Install.Verify)
                is DownloadResult.InsufficientSpace ->
                    return State.Failed(EnvironmentFailure.Install.Space)
                else -> return State.Failed(EnvironmentFailure.Install.Download)
            }
            _state.value = State.Installing(Phase.Install, 0, 0)
            when (val install = TermuxBootstrap.install(zipFile(), prefixDir(), stagingDir())) {
                TermuxBootstrap.Result.Success -> Unit
                is TermuxBootstrap.Result.ChecksumMismatch ->
                    return State.Failed(EnvironmentFailure.Install.Verify)
                is TermuxBootstrap.Result.InsufficientSpace ->
                    return State.Failed(EnvironmentFailure.Install.Space)
                else -> return State.Failed(EnvironmentFailure.Install.Files)
            }
            // The unpacked prefix is what sessions need; the archive itself is not kept.
            runCatching { zipFile().delete() }
            runCatching {
                File(zipFile().parentFile, zipFile().name + ".part").delete()
                File(zipFile().parentFile, zipFile().name + ".part.json").delete()
            }
            // The prefix binds expect these directories to exist before the first launch.
            File(filesDir, "home").mkdirs()
            File(filesDir, "tcache").mkdirs()
        }

        if (!secondStageDone(release.version)) {
            _state.value = State.Installing(Phase.SecondStage, 0, 0)
            if (!secondStage()) return State.Failed(EnvironmentFailure.Install.Files)
            runCatching { markerFile().writeText(release.version) }
        }
        return State.Installed
    }

    private fun prefixDir() = termuxPrefixDir(filesDir)
    private fun stagingDir() = File(filesDir, "usr.bootstrap")
    private fun downloadDir() = File(filesDir, "termux")
    private fun zipFile() = File(downloadDir(), "bootstrap-$abi.zip")
    private fun markerFile() = File(downloadDir(), "second-stage.done")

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
        } finally {
            progress.cancel()
        }
    }
}

/**
 * Splits an absolute archive URL into the site root and request path that
 * [SegmentedDownloader] joins back into the same URL; null for anything that is not
 * `scheme://authority/path`.
 */
internal fun bootstrapRequest(url: String): Pair<DownloadSite, String>? {
    val schemeEnd = url.indexOf("://")
    if (schemeEnd <= 0) return null
    val pathStart = url.indexOf('/', schemeEnd + 3)
    if (pathStart < 0) return null
    val path = url.substring(pathStart + 1)
    if (path.isEmpty()) return null
    return DownloadSite(url.substring(0, pathStart)) to path
}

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
    val prefix = "/data/data/com.termux/files/usr"
    val hostBin = File(paths.filesDir, "usr/bin")
    val shell = if (File(hostBin, "bash").isFile) "$prefix/bin/bash" else "$prefix/bin/sh"
    val script = "$prefix/" + TermuxBootstrap.SECOND_STAGE_SCRIPT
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
        val finished = process.waitFor(SECOND_STAGE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            process.waitFor(10, TimeUnit.SECONDS)
        }
        !process.isAlive && process.exitValue() == 0
    }
}

private const val SECOND_STAGE_TIMEOUT_MS = 240_000L
private const val TAG = "TermuxInstaller"

/** The unpacked Termux prefix inside the app's files directory. */
internal fun termuxPrefixDir(filesDir: File): File = File(filesDir, "usr")

/**
 * The process-wide [TermuxInstaller]: the environment backend drives it and the session
 * side asks [TermuxInstaller.installed] whether real processes may attach.
 */
internal fun termuxInstaller(context: Context): TermuxInstaller {
    val app = context.applicationContext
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
                    if (result !is DownloadResult.Success) Log.w(TAG, "bootstrap fetch failed: $result")
                }
        },
        secondStage = { runTermuxSecondStage(paths) },
    )
}
