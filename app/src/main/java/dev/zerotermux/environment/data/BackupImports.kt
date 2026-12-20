package dev.zerotermux.environment.data

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import dev.zerotermux.common.TreeSwap
import dev.zerotermux.common.deleteTree
import dev.zerotermux.common.swapTreesInPlace
import dev.zerotermux.environment.EnvironmentFailure
import dev.zerotermux.environment.TERMUX_FILES_ENTRY_PREFIX
import dev.zerotermux.environment.RootfsInstall
import dev.zerotermux.environment.RootfsSource
import dev.zerotermux.environment.UnpackFailure
import dev.zerotermux.runtime.TERMUX_FILES
import dev.zerotermux.terminal.data.RealSessions
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext

/**
 * The session side of a restore: an import blocks new shells for its environment for the
 * whole run and refuses to replace files a live session still uses. [SessionHost]
 * implements it; tests pass a fake.
 */
internal interface ImportSessionGuard {
    /** No new process may spawn for [ids] until [unblockEnvironments]. */
    fun blockEnvironments(ids: Set<Long>)

    fun unblockEnvironments(ids: Set<Long>)

    /** Environment ids a live session process still belongs to. */
    fun liveEnvironmentIds(): Set<Long>
}

/**
 * Restores a Termux backup package into a Termux environment's prefix: the archive's
 * data/data/com.termux/files tree is unpacked through [RootfsUnpack] with the files/ directory
 * as its prefix and guest root, then usr/ and home/ replace the live ones as one atomic
 * set — the same "restore" the original ZeroTermux performed. States publish as
 * [RootfsInstall] under that id so the creation screen and the install service treat the
 * job like any other install. A kill mid-swap leaves .termux-old/ and .termux-import/
 * residue that [resumeInterrupted] settles before installs resume.
 */
internal class BackupImports(
    private val filesDir: File,
    private val termux: TermuxInstaller,
    private val scope: CoroutineScope,
    private val startService: () -> Unit,
    private val sessions: ImportSessionGuard,
    private val unpack: suspend (File, File, File, RootfsSource, String, File?, (Long) -> Unit) -> RootfsUnpack.Result,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    /** Import position per job key; the environment id is the only key used. */
    private val _states = MutableStateFlow<Map<Long, RootfsInstall>>(emptyMap())
    val states: StateFlow<Map<Long, RootfsInstall>> = _states

    private val _activeJobs = MutableStateFlow(0)
    val activeJobs: StateFlow<Int> = _activeJobs

    private val jobs = ConcurrentHashMap<Long, kotlinx.coroutines.Job>()

    fun stateOf(id: Long): RootfsInstall =
        _states.value[id] ?: RootfsInstall.Idle

    /** Whether an import into [id] is running. */
    fun importing(id: Long): Boolean = jobs[id]?.isActive == true

    /**
     * Starts the restore of [archive] (the app-owned copy a backup pick staged under
     * filesDir) into environment [id]'s prefix. A no-op while one is already running for
     * that environment; [onDone] receives the terminal state. The copy is claimed under
     * [id] until the job ends — a distro install sharing it keeps it alive past this
     * job's finish.
     */
    fun importTermux(
        id: Long,
        archive: File,
        compression: String,
        entryPrefix: String = TERMUX_FILES_ENTRY_PREFIX,
        onDone: (Boolean) -> Unit = {},
    ) {
        val job = synchronized(jobs) {
            if (jobs[id]?.isActive == true) return
            PickedBackups.claimTermux(id, archive)
            _activeJobs.update { it + 1 }
            startService()
            scope.launch(dispatcher) {
                // The environment cannot start a session while its files are replaced;
                // the block lifts when the job ends, like the delete path's.
                sessions.blockEnvironments(setOf(id))
                try {
                    onDone(runImport(id, archive, compression, entryPrefix))
                } catch (e: CancellationException) {
                    onDone(false)
                    throw e
                } finally {
                    sessions.unblockEnvironments(setOf(id))
                }
            }.also { jobs[id] = it }
        }
        job.invokeOnCompletion {
            jobs.remove(id, job)
            _activeJobs.update { it - 1 }
            PickedBackups.releaseTermux(filesDir, id)
        }
    }

    /** Signals the running import to stop; partial files under filesDir stay for a retry. */
    fun cancel(id: Long) {
        jobs[id]?.cancel()
    }

    /** [cancel] plus a wait for the import coroutine to fully stop. */
    suspend fun cancelAndWait(id: Long) {
        val job = jobs[id] ?: return
        job.cancel()
        job.join()
    }

    /** Ids with an import still running; the install service's timeout cancels them all. */
    fun activeIds(): List<Long> = jobs.filterValues { it.isActive }.keys.toList()

    /**
     * Startup recovery for an import killed mid-restore: scans every environment for the
     * residue a swap leaves (.termux-old/, .termux-import/, .termux-restored) and settles
     * it before installs resume. Called once per process by the environment backend.
     */
    fun resumeInterrupted() {
        val root = File(filesDir, "environments")
        val dirs = root.listFiles()?.filter { it.isDirectory } ?: return
        for (dir in dirs) {
            val id = dir.name.toLongOrNull() ?: continue
            val residue = termuxImportAsideDir(filesDir, id).isDirectory ||
                termuxImportStagingDir(filesDir, id).exists() ||
                termuxImportRestoredMarker(filesDir, id).isFile
            if (residue) recover(id)
        }
    }

    private fun recover(id: Long) {
        val job = synchronized(jobs) {
            if (jobs[id]?.isActive == true) return
            _activeJobs.update { it + 1 }
            startService()
            scope.launch(dispatcher) {
                sessions.blockEnvironments(setOf(id))
                try {
                    completeInterrupted(id)
                } finally {
                    sessions.unblockEnvironments(setOf(id))
                }
            }.also { jobs[id] = it }
        }
        job.invokeOnCompletion {
            jobs.remove(id, job)
            _activeJobs.update { it - 1 }
        }
    }

    /**
     * Settles what an interrupted import left. The restored marker means the swap was
     * recorded before the kill, so only residue cleanup remains; the swap-done marker
     * inside the aside dir means the set landed but the bookkeeping after it did not,
     * so the restore is recorded now and the new trees stay. Without either marker the
     * pre-import state wins: wherever an old tree was moved aside it goes back, and a
     * target holding a tree whose staging source is gone can only be a placed new one —
     * dropped, since the swap never recorded a restore. Untouched trees keep whatever
     * they held. The environment then goes through install(), which re-verifies the
     * prefix the same way a fresh start would.
     */
    private fun completeInterrupted(id: Long) {
        val asideDir = termuxImportAsideDir(filesDir, id)
        val staging = termuxImportStagingDir(filesDir, id)
        val restoredMarker = termuxImportRestoredMarker(filesDir, id)
        // Lives inside the aside dir so it is swept with the rest of the residue.
        val swapDone = File(asideDir, ".swap-done")
        setState(id, RootfsInstall.Installing(RootfsInstall.Phase.Unpack))
        try {
            if (!restoredMarker.isFile) {
                if (swapDone.isFile) {
                    // The swap completed; the kill only lost the bookkeeping after it.
                    // Finish recording the restore so install() treats the prefix the
                    // same way the live path's markRestored leaves it.
                    termux.markRestored(id)
                    restoredMarker.writeText("")
                } else {
                    val trees = listOf(
                        Triple(
                            File(staging, "usr"),
                            termuxPrefixDir(filesDir, id),
                            File(asideDir, "usr"),
                        ),
                        Triple(
                            File(staging, "home"),
                            termuxHomeDir(filesDir, id),
                            File(asideDir, "home"),
                        ),
                    )
                    // The aside dir exists exactly when the swap started; without it
                    // nothing was ever displaced and every target still holds its
                    // pre-import tree.
                    val swapStarted = asideDir.isDirectory
                    // A missing staging source only proves the new tree was placed
                    // while the staging dir itself survives: once staging is gone —
                    // a failed swap's cleanup, or the post-swap delete — src absence
                    // says nothing, and an untouched old tree must be kept.
                    val stagingPresent = staging.isDirectory
                    var rollbackOk = true
                    for ((src, dst, aside) in trees) {
                        when {
                            aside.exists() -> {
                                // The old tree was displaced: whatever sits at the
                                // target now is the new one, placed or half-placed,
                                // so it goes and the old returns.
                                if (!returnPlacedTree(src, dst)) rollbackOk = false
                                if (!aside.renameTo(dst)) {
                                    logWarn("backup recovery could not restore ${aside.path}")
                                    rollbackOk = false
                                }
                            }
                            swapStarted && stagingPresent && dst.exists() && !src.exists() ->
                                // No old tree was displaced for this name, yet the
                                // target holds a tree whose staging source is gone:
                                // the placed new one. The pre-import state had
                                // nothing there.
                                if (!returnPlacedTree(src, dst)) rollbackOk = false
                            else -> Unit
                        }
                    }
                    if (!rollbackOk) {
                        // The residue stays for the next launch to retry: deleting
                        // staging now would erase the source-presence signal the
                        // retry still needs to tell placed trees from untouched olds.
                        logWarn("backup recovery could not restore pre-import trees for environment $id")
                        setState(
                            id,
                            RootfsInstall.Failed(EnvironmentFailure.Install.Files, RootfsInstall.Phase.Unpack),
                        )
                        return
                    }
                    // The targets hold the pre-import trees again; the marker tells a
                    // later pass that only residue cleanup remains, so a half-done
                    // deleteTree is retried as cleanup instead of rolling back twice.
                    restoredMarker.writeText("")
                }
            }
            deleteTree(staging.toPath())
            deleteTree(asideDir.toPath())
            // Same rule as the success path: the marker stays while residue does, so a
            // cleanup that only half-worked is retried as cleanup, never as a rollback.
            if (!staging.exists() && !asideDir.exists()) restoredMarker.delete()
            termux.install(id)
            setState(id, RootfsInstall.Idle)
        } catch (e: Exception) {
            logWarn("backup recovery failed for environment $id", e)
            setState(id, RootfsInstall.Failed(EnvironmentFailure.Install.Files, RootfsInstall.Phase.Unpack))
        }
    }

    /**
     * Returns a placed new tree to its staging slot so the source's presence keeps
     * meaning "this target was never swapped" if recovery has to run again; deletes
     * the target when the slot is taken or the staging tree is already gone. False
     * when the target could not be cleared.
     */
    private fun returnPlacedTree(src: File, dst: File): Boolean {
        if (!dst.exists()) return true
        if (!src.exists() && src.parentFile?.isDirectory == true && dst.renameTo(src)) return true
        return deleteTree(dst.toPath())
    }

    private fun setState(id: Long, state: RootfsInstall) {
        _states.update { it + (id to state) }
    }

    private suspend fun runImport(
        id: Long,
        archive: File,
        compression: String,
        entryPrefix: String,
    ): Boolean {
        val context = coroutineContext
        fun checkActive() {
            if (!context.isActive) throw CancellationException()
        }
        val staging = termuxImportStagingDir(filesDir, id)
        val asideDir = termuxImportAsideDir(filesDir, id)
        val restoredMarker = termuxImportRestoredMarker(filesDir, id)
        try {
            // The block stops new shells; a session that predates the import still holds
            // files under usr/ and home/, so replacing them now would corrupt it.
            if (id in sessions.liveEnvironmentIds()) {
                logWarn("backup import refused: environment $id has a live session")
                setState(
                    id,
                    RootfsInstall.Failed(EnvironmentFailure.Install.Files, RootfsInstall.Phase.Unpack),
                )
                return false
            }
            setState(
                id,
                RootfsInstall.Installing(
                    RootfsInstall.Phase.Unpack, 0, archive.length(),
                    unpackedTotal = archive.length() * 4,
                ),
            )
            val source = RootfsSource(
                itemId = "backup-import",
                url = "local://${archive.name}",
                sha256 = "",
                size = archive.length(),
                chunkSize = null,
                chunkSha256 = emptyList(),
                format = "zerotermux-backup",
                compression = compression,
                distribution = "termux",
                release = "",
                installedSize = archive.length() * 4,
                entryPrefix = entryPrefix,
            )
            deleteTree(staging.toPath())
            val envDir = termuxEnvDir(filesDir, id)
            // A previous interrupted restore's residue is swept first: this import
            // supersedes whatever the old trees held.
            deleteTree(asideDir.toPath())
            restoredMarker.delete()
            // usr/ and home/ move under the environment's files directory, so a member's
            // rel path ("usr/bin/x", "home/y") resolves under it once the import lands —
            // the unpacker spells hard-link groups against that final root, and absolute
            // links inside the com.termux files prefix resolve into the tree.
            val result = unpack(archive, staging, termuxFilesDir(filesDir, id), source, TERMUX_FILES, null) { bytes ->
                checkActive()
                setState(
                    id,
                    RootfsInstall.Installing(
                        RootfsInstall.Phase.Unpack,
                        downloadedBytes = archive.length(),
                        totalBytes = archive.length(),
                        unpackedBytes = bytes,
                        unpackedTotal = archive.length() * 4,
                    ),
                )
            }
            checkActive()
            if (result !is RootfsUnpack.Result.Success) {
                deleteTree(staging.toPath())
                val failure = result as RootfsUnpack.Result.Failure
                logWarn(
                    "backup import unpack failed: kind=${failure.kind} entry=${failure.entry} " +
                        "message=${failure.message}",
                )
                setState(
                    id,
                    RootfsInstall.Failed(
                        when (failure.kind) {
                            UnpackFailure.NoSpace -> EnvironmentFailure.Install.Space
                            else -> EnvironmentFailure.Install.Files
                        },
                        RootfsInstall.Phase.Unpack,
                        unpackFailure = failure.kind,
                    ),
                )
                return false
            }
            val usr = File(staging, "usr")
            val home = File(staging, "home")
            // A termux-backup tar holds the prefix only; the new environment starts with an
            // empty home, which is what the official restore leaves untouched on a fresh install.
            if (usr.isDirectory && !home.exists()) home.mkdirs()
            if (!usr.isDirectory || !home.isDirectory) {
                deleteTree(staging.toPath())
                logWarn("backup import unpack produced no usr/ for environment $id")
                setState(id, RootfsInstall.Failed(EnvironmentFailure.Install.Files, RootfsInstall.Phase.Unpack))
                return false
            }
            termuxFilesDir(filesDir, id).mkdirs()
            // The restore replaces prefix and home as one set: each old tree steps aside
            // first and only a fully landed set deletes them, so an interrupted or failed
            // swap always leaves the pre-import trees recoverable.
            swapTreesInPlace(
                listOf(
                    TreeSwap(
                        usr.toPath(),
                        termuxPrefixDir(filesDir, id).toPath(),
                        File(asideDir, "usr").toPath(),
                    ),
                    TreeSwap(
                        home.toPath(),
                        termuxHomeDir(filesDir, id).toPath(),
                        File(asideDir, "home").toPath(),
                    ),
                ),
            )
            // The set landed: mark it inside the aside dir so a kill before the
            // restore marker still lets recovery tell "swapped, bookkeeping lost"
            // from "swap interrupted". The file is swept with the rest of the residue.
            File(asideDir, ".swap-done").writeText("")
            termuxCacheDir(filesDir, id).mkdirs()
            // The restored prefix is already configured; the bootstrap's second stage does
            // not apply to it, so the marker keeps install() from trying to run it.
            termux.markRestored(id)
            // The marker records the restore before any cleanup: a kill in between leaves
            // startup recovery a completed swap to clean, not a rollback to run. Staging
            // stays until after it so a missing marker always finds it still present —
            // recovery reads that as "the placed trees are the new ones, drop them".
            restoredMarker.writeText("")
            deleteTree(staging.toPath())
            deleteTree(asideDir.toPath())
            // The marker outlives the residue it vouches for: while either directory
            // survives, the next startup still reads this as a completed swap and only
            // cleans up — deleting it early would let recovery roll a finished import
            // back to the old trees.
            if (!staging.exists() && !asideDir.exists()) restoredMarker.delete()
            setState(id, RootfsInstall.Installed)
            return true
        } catch (e: CancellationException) {
            setState(id, RootfsInstall.Idle)
            throw e
        } catch (e: Exception) {
            logWarn("termux backup import failed", e)
            // A swap that started keeps its staging for startup recovery: the
            // rollback returns placed trees to their slots, and only recovery may
            // delete them once it has recorded which trees were swapped.
            if (!asideDir.isDirectory) deleteTree(staging.toPath())
            setState(id, RootfsInstall.Failed(EnvironmentFailure.Install.Files, RootfsInstall.Phase.Unpack))
            return false
        }
    }

    private fun logWarn(message: String, error: Throwable? = null) {
        if (error == null) Log.w(TAG, message) else Log.w(TAG, message, error)
    }

    private companion object {
        const val TAG = "BackupImports"
    }
}

/**
 * The process-wide [BackupImports]: the creation screen and [RootfsInstallService] share it.
 */
internal object BackupImportJobs {
    private const val TAG = "BackupImportJobs"

    @Volatile
    private var instance: BackupImports? = null

    fun imports(context: Context): BackupImports = instance ?: synchronized(this) {
        instance ?: create(context.applicationContext).also { instance = it }
    }

    private fun create(app: Context): BackupImports {
        val termux = TermuxInstalls.installer(app)
        return BackupImports(
            filesDir = app.filesDir,
            termux = termux,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            startService = {
                try {
                    ContextCompat.startForegroundService(
                        app,
                        Intent(app, RootfsInstallService::class.java),
                    )
                } catch (e: IllegalStateException) {
                    Log.w(TAG, "import service start refused", e)
                }
            },
            sessions = RealSessions.host(app),
            unpack = { archive, staging, finalRoot, source, guestRoot, ownershipFile, onBytes ->
                RootfsUnpack.unpack(
                    archive, staging, finalRoot, source,
                    ownershipFile = ownershipFile,
                    onBytes = onBytes,
                    guestRoot = guestRoot,
                )
            },
        )
    }
}
