package dev.zerotermux.environment.data

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import dev.zerotermux.BuildConfig
import dev.zerotermux.catalog.BootstrapItem
import dev.zerotermux.catalog.data.CatalogRepository
import dev.zerotermux.catalog.data.CatalogStore
import dev.zerotermux.common.deleteTree
import dev.zerotermux.download.DownloadChunks
import dev.zerotermux.download.DownloadRequest
import dev.zerotermux.download.DownloadResult
import dev.zerotermux.download.DownloadSite
import dev.zerotermux.download.NetworkState
import dev.zerotermux.download.data.NetworkMonitor
import dev.zerotermux.download.data.fetchDownload
import dev.zerotermux.download.data.resolveDownloadTarget
import dev.zerotermux.environment.BootstrapSource
import dev.zerotermux.environment.EnvironmentFailure
import dev.zerotermux.environment.RootfsInstall
import dev.zerotermux.runtime.RuntimePaths
import dev.zerotermux.runtime.TERMUX_PREFIX
import dev.zerotermux.runtime.data.ProotLaunch
import dev.zerotermux.runtime.data.TermuxBootstrap
import dev.zerotermux.runtime.data.runtimePaths
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Installs the official Termux bootstrap, following doc/runtime.md: the pinned release
 * comes from the bundled registry asset and the archive itself is fetched through the
 * shared downloader — resumable `.part` files, per-block and whole-file SHA-256, the same
 * pipeline rootfs downloads use — or staged from a file the user imported. Whatever
 * produced it, the archive is verified against the pinned SHA-256, unpacked by
 * [TermuxBootstrap.install] and finished by the package's own second-stage script run
 * inside the new prefix.
 *
 * Every Termux environment installs independently under its own `environments/<id>/`
 * directory — prefix, home and package cache — so several can exist and run at once.
 * [states] is what each environment card reflects: Installing while work runs,
 * Installed once the prefix and the second stage are done, Failed with the reason
 * otherwise. A failed run is recorded on disk and stays failed across restarts until
 * [install] is called explicitly; a run killed mid-install leaves only the in-progress
 * marker, reads as [State.Interrupted] and is resumed by the backend's resumeInstalls on
 * a normal launch. A retry resumes where it stopped — the staged archive and the
 * second stage are tracked on disk, so calling [install] again only redoes what is
 * missing.
 */
internal class TermuxInstaller(
    private val filesDir: File,
    private val scope: CoroutineScope,
    private val release: () -> TermuxBootstrap.Release?,
    /**
     * The catalog's bootstrap packages; null when no verified catalog is available (no
     * cache yet or the build has no download sites), empty when the catalog lists none.
     * Production reads the catalog cache; tests inject fixed sources or null.
     */
    private val bootstrapPackages: () -> List<BootstrapSource>?,
    /** Fetches [source] into [target] with (downloaded, total) progress; the shared downloader. */
    private val fetch: suspend (BootstrapSource, File, (Long, Long) -> Unit) -> DownloadResult,
    private val networkState: StateFlow<NetworkState>?,
    /** Runs the second-stage script inside environment [id]'s prefix; false on failure. */
    private val secondStage: suspend (Long) -> Boolean,
    private val startService: () -> Unit = {},
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val offlinePauseLimitMs: Long = OFFLINE_INSTALL_LIMIT_MS,
    private val stalledDownloadLimitMs: Long = STALLED_DOWNLOAD_LIMIT_MS,
) {

    /** The install's position; the environment card reads it through [toRootfsInstall]. */
    sealed interface State {
        /** Nothing is running; the prefix may or may not be installed yet. */
        data object Idle : State

        data class Installing(
            val phase: Phase,
            /** Download progress; only Phase.Download reports real byte counts. */
            val downloadedBytes: Long = 0,
            val totalBytes: Long = 0,
        ) : State

        /** The prefix is unpacked and the second stage has run. */
        data object Installed : State

        /**
         * The last process died mid-install: `.installing` is on disk without
         * `.install-failed`. Nothing is running, but the partial state resumes where it
         * stopped — a normal launch picks it up again while repair mode leaves it waiting.
         */
        data class Interrupted(val phase: Phase) : State

        /** [phase] is the step the run died in, persisted into `.install-failed` like rootfs's. */
        data class Failed(val reason: EnvironmentFailure.Install, val phase: Phase) : State
    }

    enum class Phase { Download, Install, SecondStage }

    /** Install position per environment id; environments without an entry are not installing. */
    private val _states = MutableStateFlow<Map<Long, State>>(emptyMap())
    val states: StateFlow<Map<Long, State>> = _states

    /**
     * The same positions in the shared [RootfsInstall] vocabulary the stalled-download
     * watcher reads; byte counts only exist for the Download phase.
     */
    val rootfsStates: StateFlow<Map<Long, RootfsInstall>> = _states
        .map { installs -> installs.mapValues { (_, state) -> state.toRootfsInstall() } }
        .stateIn(scope, SharingStarted.Eagerly, emptyMap())

    /**
     * Running install jobs, counted separately from [states]: a job exists from the moment
     * [install] launches it, before the first Installing state is published, which is what the
     * foreground service keys its start/stop decision on.
     */
    private val _activeJobs = MutableStateFlow(0)
    val activeJobs: StateFlow<Int> = _activeJobs

    private val jobs = ConcurrentHashMap<Long, Job>()

    init {
        // Same guards the rootfs installer runs: a download parked on a dead network would
        // hold the foreground service open indefinitely, and a half-connected network that
        // still claims to be up stalls the byte count without ever tripping the offline
        // watcher. Both stop the download; the `.part` file stays for a later resume.
        watchOfflineInstallLimit(networkState, scope, offlinePauseLimitMs) {
            activeIds()
                .filter { (_states.value[it] as? State.Installing)?.phase == Phase.Download }
                .forEach(::cancel)
        }
        watchStalledDownloads(rootfsStates, scope, stalledDownloadLimitMs) { id ->
            if ((_states.value[id] as? State.Installing)?.phase == Phase.Download) {
                cancel(id)
            }
        }
    }

    /** Whether the environment's prefix exists on disk; sessions may only attach a real process then. */
    fun installed(id: Long): Boolean = termuxPrefixDir(filesDir, id).isDirectory

    /**
     * The install state to show for [id]; Installed once the prefix and marker are in
     * place. With no live job the answer comes from what the last process left on disk:
     * a recorded failure reads as [State.Failed] and an interrupted run as
     * [State.Interrupted], so a restart never turns a broken install back into idle.
     */
    fun stateOf(id: Long): State =
        _states.value[id] ?: try {
            persistedState(id)
        } catch (e: IOException) {
            // A marker that cannot be read or parsed cannot prove where the install
            // stands; the card reads idle and install() hits the same read again,
            // where it fails the run instead of guessing.
            logWarn("termux install state unreadable for environment $id", e)
            State.Idle
        }

    private fun persistedState(id: Long): State = when {
        ready(id) -> State.Installed
        else -> readFailure(id) ?: readInterrupted(id) ?: State.Idle
    }

    private fun ready(id: Long): Boolean =
        installed(id) && secondStageDone(id)

    private fun readFailure(id: Long): State.Failed? {
        val marker = failureMarker(id)
        if (!marker.isFile) return null
        val parts = marker.readText().trim().split(':')
        if (parts.size != 2) throw IOException("install failure marker is not reason:phase")
        val reason = EnvironmentFailure.Install.entries.firstOrNull { it.name == parts[0] }
            ?: throw IOException("install failure marker names an unknown reason")
        return State.Failed(reason, phaseNamed(parts[1]))
    }

    /** `.installing` survives only when the process died mid-install; the phase is its content. */
    private fun readInterrupted(id: Long): State.Interrupted? {
        val marker = installingMarker(id)
        if (!marker.isFile) return null
        return State.Interrupted(phaseNamed(marker.readText()))
    }

    /**
     * The phase a marker names; an unrecognized one means the marker is corrupt, so the
     * read fails instead of guessing where the install stood.
     */
    private fun phaseNamed(text: String): Phase =
        Phase.entries.firstOrNull { it.name == text.trim() }
            ?: throw IOException("install marker names an unknown phase")

    /**
     * Starts (or resumes) [id]'s install; a no-op while one is already running or the prefix
     * is fully installed. Raises the foreground service first so the download survives the
     * app going to the background.
     */
    fun install(id: Long) = launchInstall(id, localFile = null)

    /**
     * Starts an install that takes its bootstrap archive from [file] — the app-owned copy
     * a bootstrap pick staged under filesDir — instead of the catalog download. The file
     * is claimed like a backup restore's until the job stages it into the environment's
     * state directory; afterwards the staged copy is what every retry reads, so a resume
     * never needs the picked file again.
     */
    fun installFromFile(id: Long, file: File) = launchInstall(id, localFile = file)

    private fun launchInstall(id: Long, localFile: File?) {
        // The check and the registration must be one step: two callers racing here would
        // otherwise both pass the check and install twice.
        val job = synchronized(jobs) {
            if (jobs[id]?.isActive == true) return
            // The prefix binds expect these directories before the first launch; creating them
            // ahead of the prefix — and on every attempt — also repairs installs that were
            // killed between the prefix rename and their creation.
            termuxHomeDir(filesDir, id).mkdirs()
            termuxCacheDir(filesDir, id).mkdirs()
            if (stateOf(id) is State.Installed) return
            _activeJobs.update { it + 1 }
            startService()
            scope.launch(dispatcher) { runInstall(id, localFile) }
                .also { jobs[id] = it }
        }
        // invokeOnCompletion — not a finally inside the coroutine — because a job cancelled
        // before its first dispatch never runs its body, and the count must still balance.
        job.invokeOnCompletion {
            jobs.remove(id, job)
            _activeJobs.update { it - 1 }
        }
    }

    /** Environment ids whose install job is still running. */
    fun activeIds(): Set<Long> = jobs.filterValues { it.isActive }.keys

    /** Signals [id]'s running install to stop; the staged archive stays for a later resume. */
    fun cancel(id: Long) {
        jobs[id]?.cancel()
    }

    /** [cancel] plus a wait for the install coroutine to fully stop. */
    suspend fun cancelAndWait(id: Long) {
        val job = jobs[id] ?: return
        job.cancel()
        job.join()
    }

    /**
     * The prefix now holds a restored backup rather than the bootstrap: it is already fully
     * configured, so the second-stage marker is written and the state reads Installed —
     * install() then never unpacks or reconfigures it. An unwritable marker fails the
     * import that called this, like any other file failure.
     */
    fun markRestored(id: Long) {
        // The marker's content only records which bootstrap the prefix came from;
        // a restored backup names none, and the marker must exist either way.
        markerFile(id).apply { parentFile?.mkdirs() }
            .writeText(release()?.version ?: RESTORED_MARKER)
        clearPhase(id)
        failureMarker(id).delete()
        setState(id, State.Installed)
    }

    private fun setState(id: Long, state: State) {
        _states.update { it + (id to state) }
    }

    private suspend fun runInstall(id: Long, localFile: File?) {
        // The picked copy is claimed inside the job, like the distro install's: a job
        // cancelled before its first dispatch never runs this and can never leak a claim.
        if (localFile != null) PickedBackups.claimTermux(id, localFile)
        try {
            val result = installSteps(id, localFile)
            setState(id, result)
            // Installed means no install is in progress; a Failed result recorded its own
            // markers inside fail(). The in-progress marker goes either way.
            if (result !is State.Failed) {
                clearPhase(id)
                failureMarker(id).delete()
            }
        } catch (e: CancellationException) {
            // A cancelled install reads as nothing running; its staged files stay for resume.
            clearPhase(id)
            _states.update { it - id }
            throw e
        } catch (e: Exception) {
            logWarn("termux install failed for environment $id", e)
            val phase = (_states.value[id] as? State.Installing)?.phase ?: pendingPhase(id)
            setState(id, fail(id, EnvironmentFailure.Install.Files, phase))
        } finally {
            // Staging releases the claim as soon as the state directory carries the bytes;
            // this covers a run that never reached staging or failed before it.
            if (localFile != null) PickedBackups.releaseTermux(filesDir, id)
        }
    }

    private suspend fun installSteps(id: Long, localFile: File?): State {
        val context = coroutineContext
        fun checkActive() {
            if (!context.isActive) throw CancellationException()
        }
        // stateOf() reads the markers leniently so an unreadable one only idles the
        // card; the run re-reads the same persisted state strictly — a corrupt marker
        // fails the install here instead of being deleted as if it never existed.
        persistedState(id)
        // A retry clears the recorded failure before the new run writes its own markers;
        // a delete that fails leaves a marker the next outcome overwrites anyway.
        failureMarker(id).delete()
        // A delete killed after renaming usr away leaves usr.deleting behind; clear it
        // so a re-install does not carry dead files alongside the fresh prefix.
        deleteTree(termuxDeletingDir(filesDir, id).toPath())
        val release = release() ?: return fail(id, EnvironmentFailure.Install.Files, pendingPhase(id))
        val archive = release.archive
        val zip = File(termuxStateDir(filesDir, id), archive.fileName)

        if (!installed(id)) {
            if (!zip.isFile) {
                // The archive is not on the device yet: an imported bootstrap's local copy
                // goes first, otherwise the catalog package downloads through the shared
                // fetcher — the same resumable, verified pipeline rootfs downloads use.
                markPhase(id, Phase.Download)
                setState(id, State.Installing(Phase.Download))
                if (localFile != null) {
                    if (!stageLocalArchive(localFile, zip)) {
                        return fail(id, EnvironmentFailure.Install.Files, Phase.Download)
                    }
                    // The state directory carries the bytes from here on; the picked copy
                    // is no longer needed, whether staging worked or not.
                    PickedBackups.releaseTermux(filesDir, id)
                    checkActive()
                } else {
                    if (networkState?.value?.available == false) {
                        return fail(id, EnvironmentFailure.Install.NoNetwork, Phase.Download)
                    }
                    val packages = bootstrapPackages()
                    if (packages.isNullOrEmpty()) {
                        return fail(id, EnvironmentFailure.Install.Files, Phase.Download)
                    }
                    val source = packages.firstOrNull {
                        it.sha256.equals(archive.sha256, ignoreCase = true)
                    } ?: return fail(id, EnvironmentFailure.Install.AppUpdateRequired, Phase.Download)
                    setState(id, State.Installing(Phase.Download, 0, source.size))
                    val result = fetch(source, zip) { downloaded, total ->
                        checkActive()
                        setState(id, State.Installing(Phase.Download, downloaded, total))
                    }
                    checkActive()
                    when (result) {
                        is DownloadResult.Success -> Unit
                        is DownloadResult.ChecksumMismatch -> {
                            // The archive on disk cannot be trusted; drop it and its resume state.
                            deleteDownloadResidue(zip)
                            return fail(id, EnvironmentFailure.Install.Verify, Phase.Download)
                        }
                        is DownloadResult.InsufficientSpace ->
                            return fail(id, EnvironmentFailure.Install.Space, Phase.Download)
                        is DownloadResult.Cancelled -> return State.Idle
                        else -> return fail(id, EnvironmentFailure.Install.Download, Phase.Download)
                    }
                }
            }
            // Whatever produced the staged zip — a finished download, an imported file, or
            // a previous attempt's leftover — it must be the pinned release before it
            // unpacks; the registry stays the acceptance authority for both paths.
            when (val verify = TermuxBootstrap.verify(zip, archive)) {
                TermuxBootstrap.Result.Success -> Unit
                is TermuxBootstrap.Result.ChecksumMismatch -> {
                    zip.delete()
                    return fail(id, EnvironmentFailure.Install.Verify, Phase.Download)
                }
                else -> return fail(id, EnvironmentFailure.Install.Files, Phase.Download)
            }
            checkActive()
            markPhase(id, Phase.Install)
            setState(id, State.Installing(Phase.Install))
            when (val install = TermuxBootstrap.install(
                zip,
                termuxPrefixDir(filesDir, id),
                termuxStagingDir(filesDir, id),
            )) {
                TermuxBootstrap.Result.Success -> Unit
                is TermuxBootstrap.Result.ChecksumMismatch ->
                    return fail(id, EnvironmentFailure.Install.Verify, Phase.Install)
                is TermuxBootstrap.Result.InsufficientSpace ->
                    return fail(id, EnvironmentFailure.Install.Space, Phase.Install)
                else -> return fail(id, EnvironmentFailure.Install.Files, Phase.Install)
            }
            checkActive()
            // The unpacked prefix is what sessions need; the archive itself is not kept.
            // A failed delete only leaves a stray zip the next install overwrites.
            zip.delete()
        }

        if (!secondStageDone(id)) {
            markPhase(id, Phase.SecondStage)
            setState(id, State.Installing(Phase.SecondStage))
            if (!secondStage(id)) {
                return fail(id, EnvironmentFailure.Install.Files, Phase.SecondStage)
            }
            // The marker is the second stage's proof: an unwritable one fails the install
            // like any other file failure instead of leaving a prefix that reads installed.
            markerFile(id).apply { parentFile?.mkdirs() }.writeText(release.version)
        }
        return State.Installed
    }

    /**
     * Records [reason] and the [phase] it died in — `reason:phase` in `.install-failed`,
     * the same shape rootfs's marker uses — and drops `.installing` before the caller
     * publishes [State.Failed]: once Failed is visible, a restarted process reports it
     * too. A marker that cannot be written must not keep the failure itself from being
     * recorded, so the write is best-effort and logged.
     */
    private fun fail(id: Long, reason: EnvironmentFailure.Install, phase: Phase): State.Failed {
        try {
            installingMarker(id).delete()
            failureMarker(id).apply { parentFile?.mkdirs() }.writeText("${reason.name}:$phase")
        } catch (e: Exception) {
            logWarn("termux install failure marker unwritable for environment $id", e)
        }
        return State.Failed(reason, phase)
    }

    /**
     * The step the next run enters: fetch or stage the archive without one on disk, unpack
     * with a staged one but no prefix, the second stage with a prefix. The staged name
     * comes from the release, which a failed run may not have, so any zip in the state
     * directory counts — only the archive is ever written there.
     */
    private fun pendingPhase(id: Long): Phase = when {
        installed(id) -> Phase.SecondStage
        termuxStateDir(filesDir, id).listFiles()?.any { it.extension == "zip" } == true -> Phase.Install
        else -> Phase.Download
    }

    /**
     * An imported bootstrap's archive is already a file on the device: the picked copy is
     * copied into the download slot, and the registry checksum check that follows every
     * obtain path decides whether it is the bootstrap this app accepts.
     */
    private fun stageLocalArchive(local: File, zip: File): Boolean {
        if (!local.isFile) {
            logWarn("local bootstrap archive is missing")
            return false
        }
        // Copy-then-rename: a kill mid-copy must not leave a truncated file under the
        // archive's name — the verify step would read it as a checksum failure.
        val temporary = File(zip.parentFile, zip.name + ".tmp")
        return try {
            zip.parentFile?.mkdirs()
            local.copyTo(temporary, overwrite = true)
            if (!temporary.renameTo(zip)) {
                temporary.copyTo(zip, overwrite = true)
                temporary.delete()
            }
            true
        } catch (e: IOException) {
            temporary.delete()
            logWarn("could not stage the picked bootstrap archive", e)
            false
        }
    }

    /** Drops a finished-but-untrusted archive and the downloader's resume state beside it. */
    private fun deleteDownloadResidue(zip: File) {
        zip.delete()
        File(zip.parentFile, zip.name + ".part").delete()
        File(zip.parentFile, zip.name + ".part.json").delete()
    }

    private fun markPhase(id: Long, phase: Phase) {
        installingMarker(id).apply { parentFile?.mkdirs() }.writeText(phase.name)
    }

    private fun clearPhase(id: Long) {
        installingMarker(id).delete()
    }

    /**
     * The second stage's proof is the marker's presence: it is only ever written after the
     * stage ran to completion, so its content — which bootstrap version did — is
     * informational. Comparing it against the current release would rerun the stage on
     * every environment each time the bundled bootstrap is updated, for a script that
     * lives inside the already-unpacked prefix and cannot change under it.
     */
    private fun secondStageDone(id: Long): Boolean = markerFile(id).isFile

    private fun markerFile(id: Long) =
        File(termuxStateDir(filesDir, id), "second-stage.done")

    private fun failureMarker(id: Long) = File(termuxStateDir(filesDir, id), ".install-failed")

    private fun installingMarker(id: Long) = File(termuxStateDir(filesDir, id), ".installing")
}

/**
 * The Termux install in the shared [RootfsInstall] vocabulary the environment card reads:
 * the bootstrap download is Download, the unpack is Unpack and the second stage is Setup.
 */
internal fun TermuxInstaller.State.toRootfsInstall(): RootfsInstall = when (this) {
    TermuxInstaller.State.Idle -> RootfsInstall.Idle
    is TermuxInstaller.State.Installing -> RootfsInstall.Installing(
        phase.toRootfsPhase(),
        downloadedBytes = downloadedBytes,
        totalBytes = totalBytes,
    )
    TermuxInstaller.State.Installed -> RootfsInstall.Installed
    is TermuxInstaller.State.Interrupted -> RootfsInstall.Interrupted(phase.toRootfsPhase())
    is TermuxInstaller.State.Failed -> RootfsInstall.Failed(reason, phase.toRootfsPhase())
}

private fun TermuxInstaller.Phase.toRootfsPhase(): RootfsInstall.Phase = when (this) {
    TermuxInstaller.Phase.Download -> RootfsInstall.Phase.Download
    TermuxInstaller.Phase.Install -> RootfsInstall.Phase.Unpack
    TermuxInstaller.Phase.SecondStage -> RootfsInstall.Phase.Setup
}

/**
 * Runs the bootstrap's second-stage script inside the fresh prefix through PRoot, the same
 * launch the sessions use. The script finishes the package database setup (postinst hooks),
 * so a non-zero exit or a timeout fails the install. Output is discarded: it is package
 * manager noise, and an undrained pipe could stall the script.
 */
private suspend fun runTermuxSecondStage(paths: RuntimePaths, id: Long): Boolean {
    val shell = termuxShell(File(paths.filesDir), id)
    val script = "$TERMUX_PREFIX/" + TermuxBootstrap.SECOND_STAGE_SCRIPT
    val spec = ProotLaunch.termuxLaunch(
        paths, termuxEnvDir(File(paths.filesDir), id).path, shell, listOf(script),
        mapOf("SHELL" to shell),
    )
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
                try {
                    process.waitFor(10, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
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
private const val RESTORED_MARKER = "restored"
private const val TAG = "TermuxInstaller"

private fun logWarn(message: String, error: Throwable? = null) {
    if (error == null) Log.w(TAG, message) else Log.w(TAG, message, error)
}

/**
 * One Termux environment's directory: the same `environments/<id>` every environment owns,
 * holding the files directory the guest sees (files/), its package cache (tcache/) and the
 * app's own state (termux/, usr.bootstrap/, .termux-import/, .root-used). Deleting the
 * environment removes the whole tree.
 */
internal fun termuxEnvDir(filesDir: File, id: Long): File = File(filesDir, "environments/$id")

/**
 * The guest's `/data/data/com.termux/files`: the launch binds this whole directory, so usr, home
 * and apps are ordinary directories in it. A bind of usr alone would make the official
 * `termux-restore`, which removes and recreates `usr`, delete the host directory and then fail
 * to recreate the bind point. Nothing of the app's own state lives here.
 */
internal fun termuxFilesDir(filesDir: File, id: Long): File = File(termuxEnvDir(filesDir, id), "files")

/** The unpacked Termux prefix: `usr` of the guest's files directory. */
internal fun termuxPrefixDir(filesDir: File, id: Long): File = File(termuxFilesDir(filesDir, id), "usr")

/** The guest's `files/apps`: where add-ons, and the app's own `dev.zerotermux`, keep their files. */
internal fun termuxAppsDir(filesDir: File, id: Long): File = File(termuxFilesDir(filesDir, id), "apps")

/**
 * Where an interrupted delete parks the prefix until the whole environment tree is gone;
 * under this name it never counts as the installed prefix.
 */
internal fun termuxDeletingDir(filesDir: File, id: Long): File =
    File(termuxEnvDir(filesDir, id), "usr.deleting")

/** The environment's guest home: `home` of the guest's files directory. */
internal fun termuxHomeDir(filesDir: File, id: Long): File = File(termuxFilesDir(filesDir, id), "home")

/** The environment's package cache; the launch binds it to com.termux's cache. */
internal fun termuxCacheDir(filesDir: File, id: Long): File = File(termuxEnvDir(filesDir, id), "tcache")

/** The installer's own directory: the staged archive and the second-stage marker. */
internal fun termuxStateDir(filesDir: File, id: Long): File = File(termuxEnvDir(filesDir, id), "termux")

/** Where an interrupted unpack stages the prefix before the atomic rename. */
internal fun termuxStagingDir(filesDir: File, id: Long): File = File(termuxEnvDir(filesDir, id), "usr.bootstrap")

/** Where a backup import unpacks before its usr/ and home/ replace the live ones. */
internal fun termuxImportStagingDir(filesDir: File, id: Long): File = File(termuxEnvDir(filesDir, id), ".termux-import")

/**
 * Where an interrupted import keeps the old usr/ and home/ until the restore is
 * recorded; its presence at startup marks the replace as unfinished.
 */
internal fun termuxImportAsideDir(filesDir: File, id: Long): File = File(termuxEnvDir(filesDir, id), ".termux-old")

/**
 * Written once a restored prefix has been recorded; startup recovery reads it to tell
 * a completed swap (only residue remains) from an interrupted one.
 */
internal fun termuxImportRestoredMarker(filesDir: File, id: Long): File = File(termuxEnvDir(filesDir, id), ".termux-restored")

/** The three directories the guest's files directory holds, which older layouts kept in the environment directory. */
private val TERMUX_FILES_MEMBERS = listOf("usr", "home", "apps")

/**
 * Moves the directories of the layout that bound usr, home and apps one by one into
 * `<envDir>/files`, for every environment directory that still has them. Each is a rename
 * inside one file system, so the owner of what is inside does not matter and a tree is never
 * half-moved; a launch killed between two renames finds the remaining ones on the next run,
 * which finishes the move. An environment without the old layout is left alone. Returns the
 * ids whose move failed; their old directories stay where they were.
 */
internal fun migrateTermuxLayouts(filesDir: File): List<Long> {
    val failed = mutableListOf<Long>()
    val environments = File(filesDir, "environments").listFiles { file -> file.isDirectory }.orEmpty()
    for (envDir in environments) {
        val target = File(envDir, "files")
        // A Termux environment has a prefix in one of the two places; a rootfs one has neither.
        val isTermux = File(envDir, "usr").isDirectory || File(target, "usr").isDirectory
        if (!isTermux) continue
        val ok = try {
            target.mkdirs()
            for (name in TERMUX_FILES_MEMBERS) {
                val source = File(envDir, name)
                val destination = File(target, name)
                if (source.exists() && !destination.exists()) {
                    Files.move(source.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
                }
            }
            true
        } catch (e: IOException) {
            logWarn("termux layout migration of ${envDir.path} failed", e)
            false
        }
        if (!ok) envDir.name.toLongOrNull()?.let { failed += it }
    }
    return failed
}

/**
 * The one-time move of the pre-multi-Termux layout: the single environment used to keep
 * usr/, home/, tcache/ and its installer state at the files root. They become
 * `environments/<id>/` — the same tree a fresh environment gets — so no legacy path
 * survives. Only directories that exist move; an environment that was never installed
 * leaves nothing behind.
 */
internal fun migrateTermuxFiles(filesDir: File, id: Long) {
    val envDir = termuxEnvDir(filesDir, id)
    envDir.mkdirs()
    val moves = listOf(
        "usr" to "usr",
        "home" to "home",
        "tcache" to "tcache",
        "termux" to "termux",
        "usr.bootstrap" to "usr.bootstrap",
        ".termux-import" to ".termux-import",
    )
    for ((from, to) in moves) {
        val source = File(filesDir, from)
        val target = File(envDir, to)
        // The default-environment links of the app's files directory are symbolic links to
        // directories: only a real directory is an old layout's tree.
        if (!source.isDirectory || Files.isSymbolicLink(source.toPath()) || target.exists()) continue
        // Only a rename moves the tree: a copy fallback could leave a half-moved
        // environment, so a failure keeps the source for the next launch's retry.
        if (!source.renameTo(target)) {
            logWarn("termux migration could not move ${source.path}")
        }
    }
}

/**
 * The request [source.url] describes: a site-relative path is fetched from every configured
 * site so the downloader can split across them; an absolute URL pins one site. The url
 * shape is the shared [resolveDownloadTarget] rule, the same definition catalog parsing
 * validates against, so an accepted catalog url can never fail here.
 */
internal fun bootstrapRequest(url: String, sites: List<DownloadSite>): Pair<List<DownloadSite>, String>? =
    resolveDownloadTarget(url, sites)

/**
 * Fetches the catalog bootstrap archive into [target]: the size and checksums come from the
 * catalog entry itself, then the shared downloader does the verified, resumable fetch.
 * [onProgress] gets (downloaded, total) byte counts.
 */
internal suspend fun fetchBootstrapArchive(
    source: BootstrapSource,
    target: File,
    sites: List<DownloadSite>,
    networkState: StateFlow<NetworkState>?,
    onProgress: (Long, Long) -> Unit,
): DownloadResult {
    val (siteList, path) = bootstrapRequest(source.url, sites)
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

/**
 * The catalog's bootstrap packages as install sources, or null when this build cannot
 * offer a catalog: no configured download sites or no verified catalog cache. The cache
 * is the last verified catalog — the same trust the creation page's lists read.
 */
private fun bootstrapPackages(app: Context): List<BootstrapSource>? {
    if (DownloadSite.all(app).isEmpty()) return null
    val cached = CatalogStore.readCache(
        CatalogRepository.cacheDir(app),
        BuildConfig.CATALOG_PUBLIC_KEY,
    ) ?: return null
    return cached.catalog.items.filterIsInstance<BootstrapItem>().map { item ->
        BootstrapSource(
            url = item.url,
            sha256 = item.sha256,
            size = item.size,
            chunkSize = item.chunks?.chunkSize,
            chunkSha256 = item.chunks?.sha256.orEmpty(),
        )
    }
}

/**
 * The process-wide [TermuxInstaller]: the environment backend drives installs,
 * [RootfsInstallService] watches [TermuxInstaller.activeJobs] and
 * [BackupImports] marks restored prefixes — they must share this one instance.
 */
internal object TermuxInstalls {
    @Volatile
    private var instance: TermuxInstaller? = null

    fun installer(context: Context): TermuxInstaller = instance ?: synchronized(this) {
        instance ?: create(context.applicationContext).also { instance = it }
    }

    private fun create(app: Context): TermuxInstaller {
        val paths = runtimePaths(app)
        val monitor = NetworkMonitor(app)
        return TermuxInstaller(
            filesDir = app.filesDir,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            release = { TermuxBootstrap.load(app.assets) },
            bootstrapPackages = { bootstrapPackages(app) },
            fetch = { source, target, onProgress ->
                fetchBootstrapArchive(
                    source, target, DownloadSite.all(app), monitor.state, onProgress,
                ).also { result ->
                    if (result !is DownloadResult.Success) {
                        logWarn("bootstrap fetch failed: $result")
                    }
                }
            },
            networkState = monitor.state,
            secondStage = { id -> runTermuxSecondStage(paths, id) },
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
