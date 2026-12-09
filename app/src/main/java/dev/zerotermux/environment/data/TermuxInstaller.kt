package dev.zerotermux.environment.data

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import dev.zerotermux.common.deleteTree
import dev.zerotermux.environment.EnvironmentFailure
import dev.zerotermux.environment.RootfsInstall
import dev.zerotermux.runtime.RuntimePaths
import dev.zerotermux.runtime.TERMUX_PREFIX
import dev.zerotermux.runtime.data.ProotLaunch
import dev.zerotermux.runtime.data.TermuxBootstrap
import dev.zerotermux.runtime.data.runtimePaths
import dev.zerotermux.runtime.data.termuxAbi
import java.io.File
import java.io.IOException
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
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Installs the official Termux bootstrap that ships inside the app, following
 * doc/runtime.md: the pinned release comes from the bundled registry asset and the
 * archive itself is a bundled asset installed by `tools/upstream.py prepare` — nothing
 * is fetched at run time. The archive is copied out, verified against the pinned
 * SHA-256, unpacked by [TermuxBootstrap.install] and finished by the package's own
 * second-stage script run inside the new prefix.
 *
 * Every Termux environment installs independently under its own `environments/<id>/`
 * directory — prefix, home and package cache — so several can exist and run at once.
 * [states] is what each environment card reflects: Installing while work runs,
 * Installed once the prefix and the second stage are done, Failed with the reason
 * otherwise. A failed run is recorded on disk and stays failed across restarts until
 * [install] is called explicitly; a run killed mid-install leaves only the in-progress
 * marker, reads as [State.Interrupted] and is resumed by the backend's resumeInstalls on
 * a normal launch. A retry resumes where it stopped — the second stage is tracked by a
 * marker, so calling [install] again only redoes what is missing.
 */
internal class TermuxInstaller(
    private val filesDir: File,
    private val scope: CoroutineScope,
    private val release: () -> TermuxBootstrap.Release?,
    private val abi: String?,
    /**
     * Copies the bundled archive for [archive] into [target]; false when the asset is
     * missing or unreadable. Production reads it from the app's assets; tests inject a
     * file copy, which is also what proves no network is involved.
     */
    private val bundledArchive: suspend (TermuxBootstrap.Archive, File) -> Boolean,
    /** Runs the second-stage script inside environment [id]'s prefix; false on failure. */
    private val secondStage: suspend (Long) -> Boolean,
    private val startService: () -> Unit = {},
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

    /** The install's position; the environment card reads it through [toRootfsInstall]. */
    sealed interface State {
        /** Nothing is running; the prefix may or may not be installed yet. */
        data object Idle : State

        data class Installing(val phase: Phase) : State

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

    enum class Phase { Install, SecondStage }

    /** Install position per environment id; environments without an entry are not installing. */
    private val _states = MutableStateFlow<Map<Long, State>>(emptyMap())
    val states: StateFlow<Map<Long, State>> = _states

    /**
     * Running install jobs, counted separately from [states]: a job exists from the moment
     * [install] launches it, before the first Installing state is published, which is what the
     * foreground service keys its start/stop decision on.
     */
    private val _activeJobs = MutableStateFlow(0)
    val activeJobs: StateFlow<Int> = _activeJobs

    private val jobs = ConcurrentHashMap<Long, Job>()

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
        installed(id) && secondStageDone(id, release()?.version)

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
     * is fully installed. Raises the foreground service first so the unpack survives the app
     * going to the background.
     */
    fun install(id: Long) {
        // The check and the registration must be one step: two callers racing here would
        // otherwise both pass the check and unpack twice.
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
            scope.launch(dispatcher) { runInstall(id) }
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
        release()?.version?.let { version ->
            markerFile(id).apply { parentFile?.mkdirs() }.writeText(version)
        }
        clearPhase(id)
        failureMarker(id).delete()
        setState(id, State.Installed)
    }

    private fun setState(id: Long, state: State) {
        _states.update { it + (id to state) }
    }

    private suspend fun runInstall(id: Long) {
        try {
            val result = installSteps(id)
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
        }
    }

    private suspend fun installSteps(id: Long): State {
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
        val release = release()
        val archive = abi?.let { release?.archives?.get(it) }
        if (release == null || archive == null) {
            return fail(id, EnvironmentFailure.Install.Files, pendingPhase(id))
        }

        if (!installed(id)) {
            // The in-progress marker names the phase a kill would leave behind; it is
            // rewritten as the install advances and removed when the run ends.
            markPhase(id, Phase.Install)
            setState(id, State.Installing(Phase.Install))
            // The bundled archive is copied out of the assets first: TermuxBootstrap works
            // on files, and the copy doubles as the space the unpack then needs accounted for.
            if (!bundledArchive(archive, zipFile(id))) {
                return fail(id, EnvironmentFailure.Install.Files, Phase.Install)
            }
            checkActive()
            when (val verify = TermuxBootstrap.verify(zipFile(id), archive)) {
                TermuxBootstrap.Result.Success -> Unit
                is TermuxBootstrap.Result.ChecksumMismatch ->
                    return fail(id, EnvironmentFailure.Install.Verify, Phase.Install)
                else -> return fail(id, EnvironmentFailure.Install.Files, Phase.Install)
            }
            when (val install = TermuxBootstrap.install(
                zipFile(id),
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
            zipFile(id).delete()
        }

        if (!secondStageDone(id, release.version)) {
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

    /** The step the next run enters: unpack without a prefix, the second stage with one. */
    private fun pendingPhase(id: Long): Phase =
        if (installed(id)) Phase.SecondStage else Phase.Install

    private fun markPhase(id: Long, phase: Phase) {
        installingMarker(id).apply { parentFile?.mkdirs() }.writeText(phase.name)
    }

    private fun clearPhase(id: Long) {
        installingMarker(id).delete()
    }

    /**
     * The second stage's proof is the marker's content: a missing file means it never
     * ran, and an unreadable one throws — a read failure must not pass for "done".
     */
    private fun secondStageDone(id: Long, version: String?): Boolean {
        if (version == null) return false
        val marker = markerFile(id)
        return marker.isFile && marker.readText() == version
    }

    private fun zipFile(id: Long) =
        File(termuxStateDir(filesDir, id), "bootstrap-$abi.zip")

    private fun markerFile(id: Long) =
        File(termuxStateDir(filesDir, id), "second-stage.done")

    private fun failureMarker(id: Long) = File(termuxStateDir(filesDir, id), ".install-failed")

    private fun installingMarker(id: Long) = File(termuxStateDir(filesDir, id), ".installing")
}

/**
 * The Termux install in the shared [RootfsInstall] vocabulary the environment card reads:
 * the bootstrap unpack is the Unpack step and the second stage is Setup — the bundled
 * archive is no download, so no byte counts are reported.
 */
internal fun TermuxInstaller.State.toRootfsInstall(): RootfsInstall = when (this) {
    TermuxInstaller.State.Idle -> RootfsInstall.Idle
    is TermuxInstaller.State.Installing -> RootfsInstall.Installing(phase.toRootfsPhase())
    TermuxInstaller.State.Installed -> RootfsInstall.Installed
    is TermuxInstaller.State.Interrupted -> RootfsInstall.Interrupted(phase.toRootfsPhase())
    is TermuxInstaller.State.Failed -> RootfsInstall.Failed(reason, phase.toRootfsPhase())
}

/** Termux's two steps on the shared three-step scale: no download, so Install unpacks and SecondStage sets up. */
private fun TermuxInstaller.Phase.toRootfsPhase(): RootfsInstall.Phase = when (this) {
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

/**
 * Logcat is best-effort: the android.jar stubs unit tests run against throw here, and a
 * logging failure must never keep an install's own failure state from being recorded.
 */
private fun logWarn(message: String, error: Throwable? = null) {
    runCatching {
        if (error == null) Log.w(TAG, message) else Log.w(TAG, message, error)
    }
}

/**
 * One Termux environment's directory: the same `environments/<id>` every environment owns,
 * holding its prefix (usr/), home, package cache (tcache/) and installer state (termux/,
 * usr.bootstrap/, .termux-import/). Deleting the environment removes the whole tree.
 */
internal fun termuxEnvDir(filesDir: File, id: Long): File = File(filesDir, "environments/$id")

/** The unpacked Termux prefix, bound to the guest's com.termux prefix at launch. */
internal fun termuxPrefixDir(filesDir: File, id: Long): File = File(termuxEnvDir(filesDir, id), "usr")

/** The environment's guest home; the launch binds it to com.termux's files/home. */
internal fun termuxHomeDir(filesDir: File, id: Long): File = File(termuxEnvDir(filesDir, id), "home")

/** The environment's package cache; the launch binds it to com.termux's cache. */
internal fun termuxCacheDir(filesDir: File, id: Long): File = File(termuxEnvDir(filesDir, id), "tcache")

/** The installer's own directory: the staged archive and the second-stage marker. */
internal fun termuxStateDir(filesDir: File, id: Long): File = File(termuxEnvDir(filesDir, id), "termux")

/** Where an interrupted unpack stages the prefix before the atomic rename. */
internal fun termuxStagingDir(filesDir: File, id: Long): File = File(termuxEnvDir(filesDir, id), "usr.bootstrap")

/** Where a backup import unpacks before its usr/ and home/ replace the live ones. */
internal fun termuxImportStagingDir(filesDir: File, id: Long): File = File(termuxEnvDir(filesDir, id), ".termux-import")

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
        if (!source.isDirectory || target.exists()) continue
        try {
            if (!source.renameTo(target)) {
                source.copyRecursively(target, overwrite = false)
                if (!deleteTree(source.toPath())) {
                    logWarn("termux migration could not remove ${source.path}")
                }
            }
        } catch (e: IOException) {
            // A failed move retries on the next launch; the source stays where it was.
            logWarn("termux migration could not move ${source.path}", e)
        }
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
        return TermuxInstaller(
            filesDir = app.filesDir,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            release = { TermuxBootstrap.load(app.assets) },
            abi = termuxAbi(Build.SUPPORTED_ABIS.toList()),
            bundledArchive = { archive, target ->
                try {
                    app.assets.open(archive.asset).use { input ->
                        target.parentFile?.mkdirs()
                        target.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
                    }
                    true
                } catch (e: IOException) {
                    // A missing or unreadable asset is an install failure the caller
                    // reports as Files; other errors propagate and fail the same way.
                    false
                }
            },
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
