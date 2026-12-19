package dev.zerotermux.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import dev.zerotermux.R
import dev.zerotermux.server.AccessServerStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Keeps the process — and with it the bound sockets [AccessServer] opened — alive while
 * the MCP endpoint or remote access is switched on, so leaving the app never drops a
 * connected client. The service has no work of its own: it mirrors the access status
 * into a notification naming the listeners that are on, stops itself when both are off,
 * and its Stop action switches both listeners off — the same thing the settings pages
 * do, so the notification can never disagree with them.
 *
 * The foreground type is `specialUse`: serving the local network on the person's behalf
 * is work none of the typed categories describes honestly; the manifest carries the
 * required subtype property.
 */
internal class AccessServerService : Service() {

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
            NotificationChannel(CHANNEL_ID, getString(R.string.access_notification_channel), NotificationManager.IMPORTANCE_LOW),
        )
        scope.launch { McpConfirmationNotifier.run(this@AccessServerService) }
        scope.launch {
            AccessServers.status(this@AccessServerService).collectLatest { status ->
                if (!status.mcp.serving && !status.remoteAccess.serving) {
                    ServiceCompat.stopForeground(
                        this@AccessServerService,
                        ServiceCompat.STOP_FOREGROUND_REMOVE,
                    )
                    stopSelf()
                } else {
                    ServiceCompat.startForeground(
                        this@AccessServerService,
                        NOTIFICATION_ID,
                        notification(status),
                        foregroundType,
                    )
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            // The stores' writes flow back through the status collector, which stops the
            // service once both listeners report disabled.
            val server = AccessServers.server(this)
            server.mcpStore.setEnabled(false)
            server.remoteStore.setEnabled(false)
            return START_NOT_STICKY
        }
        // startForegroundService gives a few seconds; the collector above posts the real one.
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification(AccessServers.status(this).value),
            foregroundType,
        )
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun notification(status: AccessServerStatus): Notification {
        val launch = packageManager.getLaunchIntentForPackage(packageName)
        val pending = launch?.let {
            PendingIntent.getActivity(
                this, 0, it,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, AccessServerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val names = buildList {
            // The same names as the settings rows that turn them on.
            if (status.mcp.serving) add(getString(R.string.mcp))
            if (status.remoteAccess.serving) add(getString(R.string.remote_access))
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_terminal)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(names.joinToString(" · "))
            .setContentIntent(pending)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_terminal),
                    getString(R.string.stop),
                    stop,
                ).build(),
            )
            .setOngoing(true)
            .build()
    }

    private companion object {
        const val CHANNEL_ID = "access_servers"
        const val NOTIFICATION_ID = 2
        const val ACTION_STOP = "dev.zerotermux.app.action.STOP_ACCESS_SERVERS"
    }
}
