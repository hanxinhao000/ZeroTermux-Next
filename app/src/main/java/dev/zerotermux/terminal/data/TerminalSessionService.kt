package dev.zerotermux.terminal.data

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
import dev.zerotermux.R
import dev.zerotermux.ssh.data.SshSessions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Keeps the process — and with it every pty child [SessionHost] spawned — alive while real
 * terminal sessions run, so leaving the app or switching pages never kills a shell. The
 * service has no work of its own: it mirrors [SessionHost.runningCount] into a one-line
 * notification and stops itself when the last session ends.
 *
 * The foreground type is `specialUse`: sessions are work the person explicitly started and
 * expects to keep running, which none of the typed categories (dataSync, remoteMessaging,
 * mediaPlayback…) describes honestly; the manifest carries the required subtype property.
 */
internal class TerminalSessionService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** The type only exists from API 34; older systems take whatever the manifest declares. */
    private val foregroundType =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_sessions),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
        scope.launch {
            // Local ptys and SSH sessions share this one foreground lifetime; either kind
            // alone keeps the process — and every session in it — alive.
            combine(
                RealSessions.host(this@TerminalSessionService).runningCount,
                SshSessions.host(this@TerminalSessionService).runningCount,
            ) { pty, ssh -> pty + ssh }.collectLatest { count ->
                if (count <= 0) {
                    ServiceCompat.stopForeground(this@TerminalSessionService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    stopSelf()
                } else {
                    ServiceCompat.startForeground(
                        this@TerminalSessionService,
                        NOTIFICATION_ID,
                        notification(count),
                        foregroundType,
                    )
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // startForegroundService gives a few seconds; the collector above posts the real one.
        val running = RealSessions.host(this).runningCount.value +
            SshSessions.host(this).runningCount.value
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification(running.coerceAtLeast(1)),
            foregroundType,
        )
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        // The service only dies with its sessions already gone, or when the system takes it;
        // sessions themselves are process-level and outlive it either way.
        scope.cancel()
        super.onDestroy()
    }

    private fun notification(count: Int): Notification {
        val launch = packageManager.getLaunchIntentForPackage(packageName)
        val pending = launch?.let {
            PendingIntent.getActivity(
                this, 0, it,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_terminal)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(resources.getQuantityString(R.plurals.sessions_running, count, count))
            .setContentIntent(pending)
            .setOngoing(true)
            .build()
    }

    private companion object {
        const val CHANNEL_ID = "terminal_sessions"
        const val NOTIFICATION_ID = 1
    }
}
