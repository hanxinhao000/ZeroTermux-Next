package io.zerotermux.next.environment.data

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import io.zerotermux.next.R
import io.zerotermux.next.environment.RootfsInstall
import io.zerotermux.next.environment.label
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Keeps the process alive while a rootfs download or install runs, so leaving the creation
 * screen or switching apps never kills a multi-hundred-megabyte fetch. The service has no
 * work of its own: it mirrors [RootfsInstaller.states] into a progress notification and stops
 * itself when the last install ends. The foreground type is `dataSync` — moving catalog data
 * to the device is exactly what that type describes.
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
            RootfsInstalls.installer(this@RootfsInstallService).states.collectLatest { states ->
                val active = states.entries.firstOrNull { it.value is RootfsInstall.Installing }
                if (active == null) {
                    ServiceCompat.stopForeground(
                        this@RootfsInstallService,
                        ServiceCompat.STOP_FOREGROUND_REMOVE,
                    )
                    stopSelf()
                } else {
                    ServiceCompat.startForeground(
                        this@RootfsInstallService,
                        NOTIFICATION_ID,
                        notification(active.key, active.value as RootfsInstall.Installing),
                        foregroundType,
                    )
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // startForegroundService gives a few seconds; the collector above posts the real one.
        val states = RootfsInstalls.installer(this).states.value
        val active = states.entries.firstOrNull { it.value is RootfsInstall.Installing }
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification(
                active?.key,
                active?.value as? RootfsInstall.Installing,
            ),
            foregroundType,
        )
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun notification(
        activeId: Long?,
        active: RootfsInstall.Installing?,
    ): Notification {
        val launch = packageManager.getLaunchIntentForPackage(packageName)
        val pending = launch?.let {
            PendingIntent.getActivity(
                this, 0, it,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }
        val env = activeId?.let { id ->
            EnvironmentListing.backend(this).snapshot.value.environments.firstOrNull { it.id == id }
        }
        val title = env?.customName
            ?: env?.let { getString(it.distribution.label) }
            ?: getString(R.string.app_name)
        val text = active?.let { progressText(it) }
            ?: getString(R.string.install_phase_download)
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

    private fun bytesText(bytes: Long): String = when {
        bytes >= 1L shl 30 -> String.format(java.util.Locale.US, "%.1f GB", bytes / (1L shl 30).toDouble())
        bytes >= 1L shl 20 -> "${bytes shr 20} MB"
        bytes >= 1L shl 10 -> "${bytes shr 10} KB"
        else -> "$bytes B"
    }

    private companion object {
        const val CHANNEL_ID = "rootfs_installs"
        const val NOTIFICATION_ID = 2
    }
}
