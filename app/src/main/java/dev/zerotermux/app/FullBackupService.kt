package dev.zerotermux.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import dev.zerotermux.R

/**
 * Keeps the process alive while a full data package is written or restored, so leaving the page
 * or switching apps does not kill a multi-gigabyte run. It has no work of its own: the controller
 * starts it when a run begins and stops it when the run ends.
 */
internal class FullBackupService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.notification_channel_full_backup), NotificationManager.IMPORTANCE_LOW),
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_terminal)
            .setContentTitle(getString(R.string.full_backup_notification))
            .setOngoing(true)
            .build()
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
        return START_NOT_STICKY
    }

    /** The system's data-sync budget ran out: stopping the run keeps the live data as it was. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        FullBackupController.get(application).cancel()
        stopSelf(startId)
    }

    private companion object {
        const val CHANNEL_ID = "full_backup"
        const val NOTIFICATION_ID = 7421
    }
}
