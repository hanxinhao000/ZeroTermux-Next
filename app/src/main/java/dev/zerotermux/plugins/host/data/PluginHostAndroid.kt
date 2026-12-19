package dev.zerotermux.plugins.host.data

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.annotation.SuppressLint
import dev.zerotermux.R
import dev.zerotermux.plugins.host.HostCallException
import dev.zerotermux.plugins.host.HostClipboard
import dev.zerotermux.plugins.host.HostNotificationsOffException
import dev.zerotermux.plugins.host.HostNotifier
import dev.zerotermux.plugins.host.HostVibrator

/**
 * The real [HostNotifier], [HostClipboard] and [HostVibrator] for one app context.
 * They hold no per-run state — the channel creates fresh instances per run but the
 * underlying services are process-wide anyway.
 */

/** Posts on the app's plugin notification channel, created on first use. */
internal class PluginHostNotifier(
    private val context: Context,
    private val channelName: String,
) : HostNotifier {

    private val manager get() = context.getSystemService(NotificationManager::class.java)

    override fun notify(title: String, body: String, tag: String): String {
        val notifications = manager ?: throw HostCallException("notifications are not available", "unsupported")
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, channelName, NotificationManager.IMPORTANCE_DEFAULT),
        )
        // areNotificationsEnabled covers the app-op switch and, on Android 13+, the
        // POST_NOTIFICATIONS runtime permission; a blocked channel reports through
        // its importance instead.
        if (!notifications.areNotificationsEnabled() ||
            notifications.getNotificationChannel(CHANNEL_ID)?.importance ==
            NotificationManager.IMPORTANCE_NONE
        ) {
            throw HostNotificationsOffException()
        }
        val notification = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_plugins)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .build()
        notifications.notify(tag, NOTIFICATION_ID, notification)
        return tag
    }

    private companion object {
        const val CHANNEL_ID = "plugin"
        const val NOTIFICATION_ID = 0
    }
}

/** Plain-text clipboard through [ClipboardManager]; reads report null when denied. */
internal class PluginHostClipboard(private val context: Context) : HostClipboard {
    private val manager get() = context.getSystemService(ClipboardManager::class.java)

    override fun get(): String? {
        val clipboard = manager ?: return null
        return try {
            clipboard.primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)
                ?.coerceToText(context)
                ?.toString()
        } catch (e: SecurityException) {
            // Android 10+ refuses clipboard reads while the app is in the background.
            null
        }
    }

    override fun set(text: String) {
        val clipboard = manager ?: throw HostCallException("clipboard is not available", "unsupported")
        try {
            clipboard.setPrimaryClip(ClipData.newPlainText(TAG, text))
        } catch (e: SecurityException) {
            throw HostCallException("clipboard is not allowed", "permission")
        }
    }

    private companion object {
        const val TAG = "zerotermux-plugin"
    }
}

/** Vibrates through [VibratorManager] on Android 12+ and [Vibrator] below it. */
internal class PluginHostVibrator(private val context: Context) : HostVibrator {
    override fun vibrate(ms: Long) {
        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Vibrator::class.java)
        } ?: throw HostCallException("no vibrator", "unsupported")
        if (!vibrator.hasVibrator()) throw HostCallException("no vibrator", "unsupported")
        // VIBRATE is a normal install-time permission; the manifest entry lands with
        // the entrypoints task that owns AndroidManifest.xml (see the delivery notes).
        @SuppressLint("MissingPermission")
        vibrator.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
    }
}
