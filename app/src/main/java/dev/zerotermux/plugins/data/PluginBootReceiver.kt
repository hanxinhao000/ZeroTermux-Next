package dev.zerotermux.plugins.data

import android.app.ActivityManager
import android.app.ApplicationStartInfo
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * Schedules the plugin boot pass after the device finishes booting. Only the system can
 * send `BOOT_COMPLETED` (it is a protected broadcast), so the receiver is exported; the
 * job it schedules re-checks repair mode and every target's state before running
 * anything.
 *
 * Since Android 15 the system also sends `BOOT_COMPLETED` when the user brings a
 * force-stopped app back (opening it from the launcher or a shortcut), so the app can
 * re-register what the force stop cancelled. That is not a boot: a stopped app received
 * nothing at that moment before Android 15, and boot scripts are documented to run after
 * the device finished booting, so that delivery is skipped. It also arrives while the
 * interface is starting, where the job's start waited behind the first frames for the
 * main thread long enough for the system to report the app as not responding.
 */
internal class PluginBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            // 0 asks for every start record the system keeps for this app.
            val starts = context.getSystemService(ActivityManager::class.java)
                ?.getHistoricalProcessStartReasons(0).orEmpty()
                .map {
                    ProcessStart(
                        cold = it.startType == ApplicationStartInfo.START_TYPE_COLD,
                        wasForceStopped = it.wasForceStopped(),
                    )
                }
            if (leftStoppedState(starts)) return
        }
        PluginBoot.schedule(context.applicationContext)
    }
}

/** The two facts the receiver needs from one `ApplicationStartInfo` record. */
internal data class ProcessStart(val cold: Boolean, val wasForceStopped: Boolean)

/**
 * Whether the running process came out of the stopped state, given the app's start records
 * newest first. Its own start is the newest cold one: warm and hot starts of the activity
 * inside this process are recorded too, and none of them says how the process began.
 */
internal fun leftStoppedState(startsNewestFirst: List<ProcessStart>): Boolean =
    startsNewestFirst.firstOrNull { it.cold }?.wasForceStopped == true
