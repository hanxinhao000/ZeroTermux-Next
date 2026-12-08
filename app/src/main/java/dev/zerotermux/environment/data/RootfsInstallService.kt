package dev.zerotermux.environment.data

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.ServiceCompat
import dev.zerotermux.R
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.ExportJob
import dev.zerotermux.environment.RootfsInstall
import dev.zerotermux.environment.label
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Keeps the process alive while a rootfs or Termux download/install runs, so leaving the
 * creation screen or switching apps never kills a multi-hundred-megabyte fetch. The service
 * has no work of its own: it mirrors the installers' active-job counts and progress into a
 * notification and stops itself when the last job ends. The foreground type is `dataSync` —
 * moving catalog data to the device is exactly what that type describes — and [onTimeout]
 * stops the installs when the system's dataSync budget runs out.
 */
internal class RootfsInstallService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** The type only exists from API 34; older systems take whatever the manifest declares. */
    private val foregroundType =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }

    /** The newest startId delivered; stopSelf uses it so a stale stop never kills fresh work. */
    private var lastStartId: Int? = null

    /** Notification rebuild bookkeeping: at most one rebuild per [NOTIFY_INTERVAL_MS]. */
    private var lastNotifyAt = 0L
    private var lastNotifyStep: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_installs),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
        scope.launch {
            val rootfs = RootfsInstalls.installer(this@RootfsInstallService)
            val termux = TermuxInstalls.installer(this@RootfsInstallService)
            val imports = BackupImportJobs.imports(this@RootfsInstallService)
            val exporter = EnvironmentExports.exporter(this@RootfsInstallService)
            // Each job source is one pair flow (active count + states); four of those fit
            // combine's typed arity, eight raw flows would not.
            val rootfsActivity = combine(rootfs.activeJobs, rootfs.states) { jobs, states -> jobs to states }
            val termuxActivity = combine(termux.activeJobs, termux.state) { jobs, state -> jobs to state }
            val importActivity = combine(imports.activeJobs, imports.states) { jobs, states -> jobs to states }
            val exportActivity = combine(exporter.activeJobs, exporter.states) { jobs, states -> jobs to states }
            combine(rootfsActivity, termuxActivity, importActivity, exportActivity) { r, t, i, e ->
                InstallActivity(
                    rootfsActive = r.first > 0,
                    rootfsStates = r.second,
                    termuxActive = t.first > 0,
                    termuxState = t.second,
                    importActive = i.first > 0,
                    importStates = i.second,
                    exportActive = e.first > 0,
                    exportStates = e.second,
                )
            }.collectLatest { show(it) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        // startForegroundService gives a few seconds; post a placeholder now, the collector refines it.
        val (envId, _, text) = describe(currentActivity())
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification(envId, text),
            foregroundType,
        )
        return START_NOT_STICKY
    }

    /**
     * The dataSync budget ran out: stop the installs — their partial downloads stay for a
     * later resume — and stop the service, which the system expects once the limit hits.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        val rootfs = RootfsInstalls.installer(this)
        rootfs.activeIds().forEach(rootfs::cancel)
        TermuxInstalls.installer(this).cancel()
        val imports = BackupImportJobs.imports(this)
        imports.activeIds().forEach(imports::cancel)
        val exporter = EnvironmentExports.exporter(this)
        exporter.activeIds().forEach(exporter::cancel)
        stopSelf(startId)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun currentActivity(): InstallActivity {
        val rootfs = RootfsInstalls.installer(this)
        val termux = TermuxInstalls.installer(this)
        val imports = BackupImportJobs.imports(this)
        val exporter = EnvironmentExports.exporter(this)
        return InstallActivity(
            rootfsActive = rootfs.activeJobs.value > 0,
            rootfsStates = rootfs.states.value,
            termuxActive = termux.activeJobs.value > 0,
            termuxState = termux.state.value,
            importActive = imports.activeJobs.value > 0,
            importStates = imports.states.value,
            exportActive = exporter.activeJobs.value > 0,
            exportStates = exporter.states.value,
        )
    }

    private fun show(activity: InstallActivity) {
        if (!activity.anyActive) {
            ServiceCompat.stopForeground(
                this,
                ServiceCompat.STOP_FOREGROUND_REMOVE,
            )
            val id = lastStartId
            if (id == null) stopSelf() else stopSelf(id)
            return
        }
        val (envId, step, text) = describe(activity)
        val now = SystemClock.elapsedRealtime()
        if (step != lastNotifyStep || now - lastNotifyAt >= NOTIFY_INTERVAL_MS) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification(envId, text),
                foregroundType,
            )
            lastNotifyAt = now
            lastNotifyStep = step
        }
    }

    /**
     * What the notification shows: the environment id (null while nothing is known yet), a
     * step signature used for throttling, and the progress text.
     */
    private fun describe(activity: InstallActivity): Triple<Long?, String, String> {
        val rootfsInstalling = activity.rootfsStates.entries
            .firstOrNull { it.value is RootfsInstall.Installing }
        if (rootfsInstalling != null) {
            val install = rootfsInstalling.value as RootfsInstall.Installing
            return Triple(
                rootfsInstalling.key,
                "rootfs:${install.phase}",
                progressText(install),
            )
        }
        val termuxInstalling = activity.termuxState as? TermuxInstaller.State.Installing
        if (termuxInstalling != null) {
            return Triple(
                termuxEnvironmentId(),
                "termux:${termuxInstalling.phase}",
                termuxProgressText(termuxInstalling),
            )
        }
        val importInstalling = activity.importStates.entries
            .firstOrNull { it.value is RootfsInstall.Installing }
        if (importInstalling != null) {
            val install = importInstalling.value as RootfsInstall.Installing
            return Triple(
                importInstalling.key,
                "import:${install.phase}",
                progressText(install),
            )
        }
        val exportRunning = activity.exportStates.entries
            .firstOrNull { it.value is ExportJob.Running }
        if (exportRunning != null) {
            val job = exportRunning.value as ExportJob.Running
            return Triple(
                exportRunning.key,
                "export",
                getString(R.string.export_in_progress) + " · ${bytesText(job.packedBytes)}",
            )
        }
        // A job is running but has not published its phase yet.
        return Triple(null, "pending", getString(R.string.install_phase_download))
    }

    private fun termuxEnvironmentId(): Long? =
        EnvironmentListing.backend(this).snapshot.value.environments
            .firstOrNull { it.distribution == Distribution.Termux }?.id

    private fun notification(environmentId: Long?, text: String): Notification {
        val launch = packageManager.getLaunchIntentForPackage(packageName)
        val pending = launch?.let {
            PendingIntent.getActivity(
                this, 0, it,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }
        val env = environmentId?.let { id ->
            EnvironmentListing.backend(this).snapshot.value.environments.firstOrNull { it.id == id }
        }
        val title = env?.customName
            ?: env?.let { getString(it.distribution.label) }
            ?: getString(R.string.app_name)
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_terminal)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(pending)
            .setOngoing(true)
            .build()
    }

    /** "Download · 12 / 300 MB" style progress for the notification line. */
    private fun progressText(state: RootfsInstall.Installing): String {
        val phase = when (state.phase) {
            RootfsInstall.Phase.Download -> getString(R.string.install_phase_download)
            RootfsInstall.Phase.Unpack -> getString(R.string.install_phase_extract)
            RootfsInstall.Phase.Setup -> getString(R.string.install_phase_configure)
        }
        val downloaded = when (state.phase) {
            RootfsInstall.Phase.Download -> state.downloadedBytes to state.totalBytes
            else -> state.unpackedBytes to state.unpackedTotal
        }
        val (done, total) = downloaded
        if (total <= 0) return phase
        return "$phase · ${bytesText(done)} / ${bytesText(total)}"
    }

    private fun termuxProgressText(state: TermuxInstaller.State.Installing): String {
        val phase = when (state.phase) {
            TermuxInstaller.Phase.Download -> getString(R.string.install_phase_download)
            TermuxInstaller.Phase.Install -> getString(R.string.install_phase_extract)
            TermuxInstaller.Phase.SecondStage -> getString(R.string.install_phase_configure)
        }
        if (state.phase != TermuxInstaller.Phase.Download || state.totalBytes <= 0) return phase
        return "$phase · ${bytesText(state.downloadedBytes)} / ${bytesText(state.totalBytes)}"
    }

    private fun bytesText(bytes: Long): String = when {
        bytes >= 1L shl 30 -> String.format(java.util.Locale.US, "%.1f GB", bytes / (1L shl 30).toDouble())
        bytes >= 1L shl 20 -> "${bytes shr 20} MB"
        bytes >= 1L shl 10 -> "${bytes shr 10} KB"
        else -> "$bytes B"
    }

    /** A point-in-time read of the installers and the backup jobs, for collector and start. */
    private data class InstallActivity(
        val rootfsActive: Boolean,
        val rootfsStates: Map<Long, RootfsInstall>,
        val termuxActive: Boolean,
        val termuxState: TermuxInstaller.State,
        val importActive: Boolean = false,
        val importStates: Map<Long, RootfsInstall> = emptyMap(),
        val exportActive: Boolean = false,
        val exportStates: Map<Long, ExportJob> = emptyMap(),
    ) {
        val anyActive: Boolean get() = rootfsActive || termuxActive || importActive || exportActive
    }

    private companion object {
        const val CHANNEL_ID = "rootfs_installs"
        const val NOTIFICATION_ID = 2
        const val NOTIFY_INTERVAL_MS = 1_000L
    }
}
