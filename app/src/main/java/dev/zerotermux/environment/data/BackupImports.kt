package dev.zerotermux.environment.data

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import dev.zerotermux.common.deleteTree
import dev.zerotermux.environment.EnvironmentFailure
import dev.zerotermux.environment.RootfsInstall
import dev.zerotermux.environment.RootfsSource
import dev.zerotermux.environment.UnpackFailure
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
 * Restores a Termux backup package into the app's Termux prefix: the archive's
 * data/data/com.termux/files tree is unpacked through [RootfsUnpack] with the files/ directory
 * as its prefix, then usr/ and home/ replace the live ones — the same "restore" the original
 * ZeroTermux performed. States publish as [RootfsInstall] under the Termux environment id so
 * the creation screen and the install service treat the job like any other install.
 */
internal class BackupImports(
    private val filesDir: File,
    private val termux: TermuxInstaller,
    private val scope: CoroutineScope,
    private val startService: () -> Unit,
    private val unpack: suspend (File, File, File, RootfsSource, File?, (Long) -> Unit) -> RootfsUnpack.Result,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    /** Import position per job key; the Termux environment id is the only key used. */
    private val _states = MutableStateFlow<Map<Long, RootfsInstall>>(emptyMap())
    val states: StateFlow<Map<Long, RootfsInstall>> = _states

    private val _activeJobs = MutableStateFlow(0)
    val activeJobs: StateFlow<Int> = _activeJobs

    private val jobs = ConcurrentHashMap<Long, kotlinx.coroutines.Job>()

    fun stateOf(id: Long): RootfsInstall =
        _states.value[id] ?: RootfsInstall.Idle

    /** Whether a Termux import is running. */
    fun importing(id: Long): Boolean = jobs[id]?.isActive == true

    /**
     * Starts the restore of [archive] (the app-owned copy a backup pick staged under
     * filesDir) into the Termux prefix. A no-op while one is already running; [onDone]
     * receives the terminal state. The copy is claimed until the job ends — a distro
     * install sharing it keeps it alive past this job's finish.
     */
    fun importTermux(id: Long, archive: File, compression: String, onDone: (Boolean) -> Unit = {}) {
        val job = synchronized(jobs) {
            if (jobs[id]?.isActive == true) return
            PickedBackups.claimTermux(archive)
            _activeJobs.update { it + 1 }
            startService()
            scope.launch(dispatcher) {
                try {
                    onDone(runImport(id, archive, compression))
                } catch (e: CancellationException) {
                    onDone(false)
                    throw e
                }
            }.also { jobs[id] = it }
        }
        job.invokeOnCompletion {
            jobs.remove(id, job)
            _activeJobs.update { it - 1 }
            PickedBackups.releaseTermux(filesDir, archive)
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

    private fun setState(id: Long, state: RootfsInstall) {
        _states.update { it + (id to state) }
    }

    private suspend fun runImport(id: Long, archive: File, compression: String): Boolean {
        val context = coroutineContext
        fun checkActive() {
            if (!context.isActive) throw CancellationException()
        }
        val staging = File(filesDir, ".termux-import")
        try {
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
                entryPrefix = TERMUX_FILES_PREFIX,
            )
            deleteTree(staging.toPath())
            // usr/ and home/ move under filesDir itself, so a member's rel path
            // ("usr/bin/x", "home/y") resolves under filesDir once the import lands.
            val result = unpack(archive, staging, filesDir, source, null) { bytes ->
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
                runCatching {
                    Log.w(
                        TAG,
                        "backup import unpack failed: kind=${failure.kind} entry=${failure.entry} " +
                            "message=${failure.message}",
                    )
                }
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
            if (!usr.isDirectory || !home.isDirectory) {
                deleteTree(staging.toPath())
                setState(id, RootfsInstall.Failed(EnvironmentFailure.Install.Files, RootfsInstall.Phase.Unpack))
                return false
            }
            // The restore replaces the prefix wholesale, like the original app's move.
            val prefix = termuxPrefixDir(filesDir)
            if (prefix.exists()) {
                deleteTree(prefix.toPath())
                deleteTree(File(filesDir, "home").toPath())
            }
            usr.renameTo(prefix) || run {
                usr.copyRecursively(prefix, overwrite = false)
                deleteTree(usr.toPath())
            }
            home.renameTo(File(filesDir, "home")) || run {
                home.copyRecursively(File(filesDir, "home"), overwrite = false)
                deleteTree(home.toPath())
            }
            File(filesDir, "home").mkdirs()
            File(filesDir, "tcache").mkdirs()
            deleteTree(staging.toPath())
            // The restored prefix is already configured; the bootstrap's second stage does
            // not apply to it, so the marker keeps install() from trying to run it.
            termux.markRestored()
            setState(id, RootfsInstall.Installed)
            return true
        } catch (e: CancellationException) {
            setState(id, RootfsInstall.Idle)
            throw e
        } catch (e: Exception) {
            runCatching { Log.w(TAG, "termux backup import failed", e) }
            deleteTree(staging.toPath())
            setState(id, RootfsInstall.Failed(EnvironmentFailure.Install.Files, RootfsInstall.Phase.Unpack))
            return false
        }
    }

    private companion object {
        const val TAG = "BackupImports"
        const val TERMUX_FILES_PREFIX = "data/data/com.termux/files/"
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
            unpack = { archive, staging, finalRoot, source, ownershipFile, onBytes ->
                RootfsUnpack.unpack(
                    archive, staging, finalRoot, source,
                    ownershipFile = ownershipFile,
                    onBytes = onBytes,
                )
            },
        )
    }
}
