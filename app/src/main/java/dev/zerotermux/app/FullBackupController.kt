package dev.zerotermux.app

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.os.StatFs
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Log
import androidx.core.content.ContextCompat
import dev.zerotermux.common.deleteTree
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.data.EnvironmentListing
import dev.zerotermux.environment.data.ExportGate
import dev.zerotermux.environment.data.PendingExportDocuments
import dev.zerotermux.environment.data.deleteExportDocument
import dev.zerotermux.fullbackup.FullBackupContents
import dev.zerotermux.fullbackup.FullBackupError
import dev.zerotermux.fullbackup.FullBackupException
import dev.zerotermux.fullbackup.FullBackupFailure
import dev.zerotermux.fullbackup.FullBackupImportStage
import dev.zerotermux.fullbackup.FullBackupManifest
import dev.zerotermux.fullbackup.FullBackupPackageInfo
import dev.zerotermux.fullbackup.FullBackupState
import dev.zerotermux.fullbackup.readFullBackupPrefix
import dev.zerotermux.fullbackup.data.DataSwap
import dev.zerotermux.fullbackup.data.FullBackupExporter
import dev.zerotermux.fullbackup.data.FullBackupImporter
import dev.zerotermux.fullbackup.data.FullBackupNeedsRoot
import dev.zerotermux.fullbackup.data.FullBackupRestoreNeedsRoot
import dev.zerotermux.fullbackup.data.FullBackupSources
import dev.zerotermux.fullbackup.data.FullBackupSpaceException
import dev.zerotermux.fullbackup.data.FullBackupWriter
import dev.zerotermux.fullbackup.data.OsStatSource
import dev.zerotermux.fullbackup.data.OsTreeAttributes
import dev.zerotermux.fullbackup.data.RestoreChecks
import dev.zerotermux.fullbackup.data.SwapRoot
import dev.zerotermux.runtime.data.ChrootLaunch
import dev.zerotermux.runtime.data.ZtRoot
import dev.zerotermux.runtime.data.runtimePaths
import dev.zerotermux.ssh.data.AndroidKeyStoreSealer
import dev.zerotermux.terminal.data.RealSessions
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Drives the full data package from the page: one export or import at a time, every step a
 * [FullBackupState] the page shows. The work runs in this process-wide object, not in a screen,
 * so leaving the page or the app does not stop it, and [FullBackupService] keeps the process alive.
 *
 * An import never touches the live data while it runs: it restores into staging directories next
 * to it, and the switch itself happens at the start of the next process ([FullBackupStartup]),
 * so a process killed at any point leaves either the old data untouched or a verified package
 * waiting to be switched in.
 */
internal class FullBackupController private constructor(private val app: Application) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutableState = MutableStateFlow<FullBackupState>(FullBackupState.Idle)
    val state: StateFlow<FullBackupState> = mutableState.asStateFlow()

    private val su = FullBackupSu(app)
    private val version: String = try {
        app.packageManager.getPackageInfo(app.packageName, 0).versionName.orEmpty()
    } catch (_: PackageManager.NameNotFoundException) {
        ""
    }

    private var job: Job? = null

    @Volatile
    private var cancelled = false
    private var passphrase: String? = null
    private var pickedPackage: Uri? = null

    /** Only the page's own actions change the state; a busy controller ignores a second request. */
    private fun busy() = state.value is FullBackupState.Exporting ||
        state.value is FullBackupState.ImportReading ||
        state.value is FullBackupState.Importing ||
        state.value is FullBackupState.ImportDone

    // ---- export ----------------------------------------------------------------

    /** Remembers the passphrase until the person has chosen where the package goes. */
    fun prepareExport(value: String) {
        if (busy()) return
        passphrase = value
    }

    fun exportFileName(): String =
        "ZeroTermux-Next-full-" + java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.ROOT).format(java.util.Date()) + EXTENSION

    /** The picker returned: [destination] is where the package is written, null when it was dismissed. */
    fun startExport(destination: Uri?) {
        val pass = passphrase
        passphrase = null
        if (destination == null || pass == null || busy()) return
        cancelled = false
        mutableState.value = FullBackupState.Exporting(progress = null, cancelling = false)
        job = scope.launch { runExport(destination, pass) }
    }

    private fun runExport(destination: Uri, pass: String) {
        FullBackupKeepAlive.start(app)
        val held = holdEnvironments()
        PendingExportDocuments.track(app, destination)
        var failure: FullBackupError? = null
        var written = 0L
        var contents = FullBackupCounts.current(app)
        try {
            val running = runningCount()
            if (running > 0) throw Stop(FullBackupError.EnvironmentsRunning(running))
            val secrets = FullBackupSecrets.export(app)
            try {
                val sources = sources(contents, secrets.json.takeIf { secrets.count > 0 })
                val exporter = FullBackupExporter(OsStatSource, FullBackupWriter(version))
                val plan = exporter.plan(sources)
                if (plan.needsRoot && sources.su == null) throw Stop(FullBackupError.NeedsRoot)
                contents = plan.manifest.contents
                val target = app.contentResolver.openFileDescriptor(destination, "w")
                    ?: throw FileNotFoundException("the destination cannot be opened")
                try {
                    // A write-back cache reports a full disk only at close, so the room is checked first
                    // and the data is forced to disk before the package counts as written.
                    val need = plan.totalBytes + plan.totalBytes / 50 + MIN_FREE
                    val free = freeSpace(target)
                    if (free in 0 until need) throw Stop(FullBackupError.NotEnoughSpace(need, free))
                    val file = java.io.FileOutputStream(target.fileDescriptor)
                    val counted = CountingOutput(file)
                    var lastReport = 0L
                    val buffered = java.io.BufferedOutputStream(counted, BUFFER)
                    exporter.write(
                        sources, plan, buffered, pass,
                        onProgress = { done, total ->
                            val now = System.nanoTime()
                            if (now - lastReport > REPORT_NANOS) {
                                lastReport = now
                                mutableState.value = FullBackupState.Exporting(
                                    progress = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else null,
                                    cancelling = cancelled,
                                )
                            }
                        },
                        isCancelled = { cancelled },
                    )
                    buffered.flush()
                    try {
                        file.fd.sync()
                    } catch (e: java.io.SyncFailedException) {
                        val left = freeSpace(target)
                        if (left in 0 until MIN_FREE) {
                            throw java.io.IOException("No space left on device while finishing the package", e)
                        }
                        throw e
                    }
                    target.checkError()
                    written = counted.count
                } finally {
                    target.close()
                }
            } finally {
                secrets.json.fill(0)
            }
        } catch (e: CancellationException) {
            discard(destination)
            mutableState.value = FullBackupState.Idle
            return
        } catch (e: Stop) {
            failure = e.error
        } catch (e: IOException) {
            Log.w(TAG, "export failed", e)
            failure = e.toError()
        } catch (e: FullBackupException) {
            Log.w(TAG, "export failed", e)
            failure = e.toError()
        } finally {
            release(held)
        }
        if (failure != null) {
            discard(destination)
            mutableState.value = FullBackupState.ExportFailed(failure)
        } else {
            PendingExportDocuments.settle(app, destination)
            mutableState.value = FullBackupState.Exported(documentSize(destination, written), contents)
        }
    }

    private fun discard(destination: Uri) {
        if (!deleteExportDocument(app.contentResolver, destination)) {
            Log.w(TAG, "the partial package could not be deleted: $destination")
        }
        PendingExportDocuments.settle(app, destination)
    }

    /** Bytes free where the destination file lives, or -1 when the file system will not say. */
    private fun freeSpace(target: android.os.ParcelFileDescriptor): Long = try {
        val stat = android.system.Os.fstatvfs(target.fileDescriptor)
        stat.f_bavail * stat.f_frsize
    } catch (_: ErrnoException) {
        -1L
    }

    private fun documentSize(uri: Uri, fallback: Long): Long =
        app.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
            if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null
        } ?: fallback

    // ---- import ----------------------------------------------------------------

    /** The picker returned a package; its header is read now so a wrong file fails before a passphrase is asked. */
    fun pickPackage(uri: Uri?) {
        if (uri == null || busy()) return
        job = scope.launch {
            try {
                app.contentResolver.openInputStream(uri)?.use { readFullBackupPrefix(it, version) }
                    ?: throw FileNotFoundException("the package cannot be opened")
                pickedPackage = uri
                mutableState.value = FullBackupState.ImportPassphrase(wrong = false)
            } catch (e: FullBackupException) {
                Log.w(TAG, "package refused", e)
                mutableState.value = FullBackupState.ImportFailed(e.toError())
            } catch (e: IOException) {
                Log.w(TAG, "package not readable", e)
                mutableState.value = FullBackupState.ImportFailed(FullBackupError.Storage)
            }
        }
    }

    fun submitPassphrase(value: String) {
        val uri = pickedPackage ?: return
        if (state.value !is FullBackupState.ImportPassphrase) return
        mutableState.value = FullBackupState.ImportReading
        job = scope.launch {
            try {
                val inspection = app.contentResolver.openInputStream(uri)?.use { FullBackupImporter(version).inspect(it, value) }
                    ?: throw FileNotFoundException("the package cannot be opened")
                passphrase = value
                mutableState.value = FullBackupState.ImportConfirm(
                    info = FullBackupPackageInfo(
                        createdAt = inspection.manifest.createdAt,
                        appVersion = inspection.manifest.appVersion,
                        contents = inspection.manifest.contents,
                    ),
                    current = currentContents(),
                )
            } catch (e: FullBackupException) {
                Log.w(TAG, "package not opened", e)
                mutableState.value = if (e.failure == FullBackupFailure.WrongPassphrase) {
                    FullBackupState.ImportPassphrase(wrong = true)
                } else {
                    FullBackupState.ImportFailed(e.toError())
                }
            } catch (e: IOException) {
                Log.w(TAG, "package not readable", e)
                mutableState.value = FullBackupState.ImportFailed(FullBackupError.Storage)
            }
        }
    }

    fun confirmImport() {
        val uri = pickedPackage ?: return
        val pass = passphrase ?: return
        if (state.value !is FullBackupState.ImportConfirm) return
        cancelled = false
        mutableState.value = FullBackupState.Importing(FullBackupImportStage.Unpacking, progress = null, cancelling = false)
        job = scope.launch { runImport(uri, pass) }
    }

    private fun runImport(uri: Uri, pass: String) {
        FullBackupKeepAlive.start(app)
        val held = holdEnvironments()
        val dataRoot = dataRoot()
        val externalRoot = externalRoot()
        var secretsJson: ByteArray? = null
        try {
            val running = runningCount()
            if (running > 0) {
                mutableState.value = FullBackupState.ImportFailed(FullBackupError.EnvironmentsRunning(running))
                return
            }
            // A crashed earlier import may have left staging behind; start from nothing.
            clearScratch(listOfNotNull(dataRoot, externalRoot))
            Files.createDirectories(dataRoot.staging)
            externalRoot?.let { Files.createDirectories(it.staging) }
            var expected = 1L
            val checks = object : RestoreChecks {
                override fun check(manifest: FullBackupManifest) {
                    expected = (manifest.dataBytes + manifest.externalBytes).coerceAtLeast(1)
                    checkRestorable(manifest, dataRoot, externalRoot)
                }
            }
            val restored = app.contentResolver.openInputStream(uri)?.use { input ->
                FullBackupImporter(version).restore(
                    input, pass,
                    dataStaging = dataRoot.staging,
                    externalStaging = externalRoot?.staging,
                    su = su.takeIf { it.available() },
                    attributes = OsTreeAttributes(ZtRoot.programPath(runtimePaths(app))),
                    checks = checks,
                    dataReserved = DATA_RESERVED,
                    externalReserved = EXTERNAL_RESERVED,
                    onProgress = { done ->
                        val fraction = (done.toFloat() / (expected * ARCHIVE_OVERHEAD)).coerceIn(0f, 0.99f)
                        mutableState.value = FullBackupState.Importing(FullBackupImportStage.Unpacking, fraction, cancelled)
                    },
                    isCancelled = { cancelled },
                    // The checksum, then root finishing its tree (labels, link times) is what remains, and can take a while.
                    onVerifying = {
                        mutableState.value = FullBackupState.Importing(FullBackupImportStage.Verifying, progress = null, cancelling = cancelled)
                    },
                )
            } ?: throw FileNotFoundException("the package cannot be opened")
            secretsJson = restored.secretsJson
            // From here on the switch is committed: the journal is the point of no return, so cancel ends.
            mutableState.value = FullBackupState.Importing(FullBackupImportStage.Switching, progress = null, cancelling = false)
            if (cancelled) throw CancellationException("the import was cancelled")
            // The step is short; held so the page can show it before the next one replaces it.
            Thread.sleep(STAGE_VISIBLE_MS)
            FullBackupStartup.handoff(app, secretsJson, restored.manifest.hasSecrets)
            DataSwap(listOfNotNull(dataRoot, externalRoot)).writeJournal()
            mutableState.value = FullBackupState.ImportDone
            restartSoon()
        } catch (e: CancellationException) {
            clearScratch(listOfNotNull(dataRoot, externalRoot))
            FullBackupStartup.discardHandoff(app)
            mutableState.value = FullBackupState.Idle
        } catch (e: FullBackupException) {
            Log.w(TAG, "import failed", e)
            clearScratch(listOfNotNull(dataRoot, externalRoot))
            FullBackupStartup.discardHandoff(app)
            mutableState.value = FullBackupState.ImportFailed(e.toError())
        } catch (e: IOException) {
            Log.w(TAG, "import failed", e)
            clearScratch(listOfNotNull(dataRoot, externalRoot))
            FullBackupStartup.discardHandoff(app)
            mutableState.value = FullBackupState.ImportFailed(e.toError())
        } finally {
            secretsJson?.fill(0)
            // The restart is pending after a finished import, and the gate stays shut until the process ends.
            if (state.value !is FullBackupState.ImportDone) release(held)
        }
    }

    /** Space and root checks, before the first byte is written. */
    private fun checkRestorable(manifest: FullBackupManifest, data: SwapRoot, external: SwapRoot?) {
        if (manifest.suRoots.isNotEmpty() && !su.available()) throw FullBackupRestoreNeedsRoot()
        val needData = manifest.dataBytes + margin(manifest.dataBytes)
        val needExternal = if (external == null) 0L else manifest.externalBytes + margin(manifest.externalBytes)
        val freeData = StatFs(data.live.toString()).availableBytes
        val freeExternal = external?.let { StatFs(it.live.toString()).availableBytes }
        val shared = freeExternal != null && sameStorage(data.live, external.live)
        if (shared) {
            if (needData + needExternal > freeData) throw FullBackupSpaceException(needData + needExternal, freeData)
        } else {
            if (needData > freeData) throw FullBackupSpaceException(needData, freeData)
            if (freeExternal != null && needExternal > freeExternal) throw FullBackupSpaceException(needExternal, freeExternal)
        }
    }

    private fun margin(bytes: Long) = bytes / 10 + SPACE_SLACK

    private fun sameStorage(a: Path, b: Path): Boolean {
        val x = StatFs(a.toString())
        val y = StatFs(b.toString())
        return x.totalBytes == y.totalBytes && x.availableBytes == y.availableBytes
    }

    // ---- shared ----------------------------------------------------------------

    /** Cancels a running export or import, or closes a passphrase or confirmation dialog. */
    fun cancel() {
        when (val current = state.value) {
            is FullBackupState.Exporting -> {
                cancelled = true
                mutableState.value = current.copy(cancelling = true)
            }
            is FullBackupState.Importing -> if (current.stage != FullBackupImportStage.Switching) {
                cancelled = true
                mutableState.value = current.copy(cancelling = true)
            }
            is FullBackupState.ImportPassphrase, is FullBackupState.ImportConfirm -> forgetPackage()
            else -> Unit
        }
    }

    fun dismiss() {
        when (state.value) {
            is FullBackupState.Exported, is FullBackupState.ExportFailed, is FullBackupState.ImportFailed -> forgetPackage()
            else -> Unit
        }
    }

    private fun forgetPackage() {
        pickedPackage = null
        passphrase = null
        mutableState.value = FullBackupState.Idle
    }

    private fun holdEnvironments(): Set<Long> {
        val ids = EnvironmentListing.backend(app).snapshot.value.environments.map { it.id }.toSet()
        RealSessions.host(app).blockEnvironments(ids)
        ExportGate.beginExclusive()
        ids.forEach(ExportGate::begin)
        return ids
    }

    private fun release(ids: Set<Long>) {
        ids.forEach(ExportGate::end)
        ExportGate.endExclusive()
        RealSessions.host(app).unblockEnvironments(ids)
    }

    /** Environments still running or holding a session; their files change under the reader. */
    private fun runningCount(): Int {
        val live = RealSessions.host(app).liveEnvironmentIds()
        val environments = EnvironmentListing.backend(app).snapshot.value.environments
        // A chroot whose last session closed still has its mounts; the su check later catches them
        // too, but only after the app-owned data was already written.
        val mounts = try {
            java.io.File("/proc/mounts").readText()
        } catch (e: IOException) {
            Log.w(TAG, "cannot read the mount table", e)
            ""
        }
        return environments.count {
            val rootfs = File(app.filesDir, "environments/${it.id}/rootfs")
            it.status == EnvironmentStatus.Running || it.status == EnvironmentStatus.Starting || it.id in live ||
                ChrootLaunch.mountsUnder(rootfs.path, mounts).isNotEmpty()
        }
    }

    /** What the app holds now, with the size of its data as an export would count it. */
    private fun currentContents(): FullBackupContents {
        val counts = FullBackupCounts.current(app)
        val sources = sources(counts, null)
        return FullBackupExporter(OsStatSource, FullBackupWriter(version)).plan(sources).manifest.contents
    }

    private fun dataRoot() = SwapRoot(app.dataDir.toPath(), DATA_RESERVED)

    private fun externalRoot(): SwapRoot? =
        app.getExternalFilesDir(null)?.parentFile?.takeIf { it.isDirectory }?.let { SwapRoot(it.toPath(), EXTERNAL_RESERVED) }

    private fun sources(contents: FullBackupContents, secrets: ByteArray?) = FullBackupSources(
        packageName = app.packageName,
        appVersion = version,
        appUid = Process.myUid(),
        dataDir = app.dataDir.toPath(),
        dataExcludes = DATA_RESERVED,
        externalDir = externalRoot()?.live,
        externalExcludes = EXTERNAL_RESERVED,
        contents = contents,
        secretsJson = secrets,
        su = su.takeIf { it.available() },
    )

    private fun clearScratch(roots: List<SwapRoot>) = FullBackupStartup.clearScratch(app, roots)

    /** Leaves the process after the page has shown the result, so the next start can switch the data in. */
    private fun restartSoon() {
        scope.launch {
            delay(RESTART_DELAY_MS)
            val launch = app.packageManager.getLaunchIntentForPackage(app.packageName) ?: return@launch
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            app.startActivity(launch)
            Process.killProcess(Process.myPid())
        }
    }

    /** A precondition that ended an export before it wrote anything. */
    private class Stop(val error: FullBackupError) : Exception()

    private fun Throwable.toError(): FullBackupError = when (this) {
        is FullBackupSpaceException -> FullBackupError.NotEnoughSpace(needed, available)
        is FullBackupNeedsRoot, is FullBackupRestoreNeedsRoot -> FullBackupError.NeedsRoot
        is FullBackupSuException -> when {
            mountsRemain -> FullBackupError.EnvironmentsRunning(1)
            denied -> FullBackupError.NeedsRoot
            else -> FullBackupError.Storage
        }
        is FullBackupException -> when (failure) {
            FullBackupFailure.NotFullPackage -> FullBackupError.NotFullPackage
            FullBackupFailure.NewerPackage -> FullBackupError.NewerPackage(requiredAppVersion)
            FullBackupFailure.WrongPassphrase -> FullBackupError.WrongPassphrase
            FullBackupFailure.Truncated -> FullBackupError.Truncated
            FullBackupFailure.Damaged -> FullBackupError.Damaged
            FullBackupFailure.ChecksumMismatch -> FullBackupError.ChecksumMismatch
            FullBackupFailure.UnsafeEntry -> FullBackupError.UnsafeEntry
        }
        else -> if (isNoSpace()) {
            FullBackupError.NotEnoughSpace(needed = 0, available = freeBytes())
        } else {
            FullBackupError.Storage
        }
    }

    private fun Throwable.isNoSpace(): Boolean {
        var cause: Throwable? = this
        while (cause != null) {
            if (cause is ErrnoException && cause.errno == OsConstants.ENOSPC) return true
            if (cause.message?.contains("ENOSPC") == true || cause.message?.contains("No space left") == true) return true
            cause = cause.cause
        }
        return false
    }

    private fun freeBytes(): Long = StatFs(app.dataDir.path).availableBytes

    private class CountingOutput(private val target: OutputStream) : OutputStream() {
        var count = 0L
            private set

        override fun write(b: Int) {
            target.write(b)
            count++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            target.write(b, off, len)
            count += len
        }

        override fun flush() = target.flush()
        override fun close() = target.close()
    }

    companion object {
        private const val TAG = "FullBackup"
        const val EXTENSION = ".ztfull"
        private const val BUFFER = 256 * 1024
        private const val REPORT_NANOS = 150_000_000L
        private const val RESTART_DELAY_MS = 1_800L
        private const val SPACE_SLACK = 64L * 1024 * 1024
        private const val STAGE_VISIBLE_MS = 800L
        private const val MIN_FREE = 1L * 1024 * 1024

        /** A tar entry costs a 512-byte header and block padding on top of the data bytes. */
        private const val ARCHIVE_OVERHEAD = 1.06f

        /** Top-level names of the data directory left alone: the platform's, the system-rebuilt cache, and this feature's own. */
        val DATA_RESERVED: Set<String> = setOf(
            "lib", "code_cache", SwapRoot.CONTROL_NAME,
            // Names the export documents still being written; restored, it would delete the package it came from.
            "files/pending-export-documents",
        )
        val EXTERNAL_RESERVED: Set<String> = setOf(SwapRoot.CONTROL_NAME)

        @Volatile
        private var instance: FullBackupController? = null

        fun get(app: Application): FullBackupController = instance ?: synchronized(this) {
            instance ?: FullBackupController(app).also { instance = it }
        }
    }
}

/**
 * Starts [FullBackupService] for a run, so the process outlives the screen. The service stops
 * itself when the state says the run ended: a stop sent from here can arrive before the service
 * has called startForeground, which the system turns into a crash.
 */
internal object FullBackupKeepAlive {
    fun start(app: Application) {
        try {
            ContextCompat.startForegroundService(app, Intent(app, FullBackupService::class.java))
        } catch (e: IllegalStateException) {
            Log.w("FullBackup", "the full data package service start was refused", e)
        }
    }
}
