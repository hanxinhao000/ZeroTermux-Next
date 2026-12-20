package dev.zerotermux.environment.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.zerotermux.environment.TermuxFileIntents

/**
 * Receives a plugin's report that it has opened the files of a lease, and revokes that lease's
 * grants. Exported, but only senders holding the signature permission reach it, so no app
 * outside this app's signing key can release a lease.
 */
internal class TermuxFileReleaseReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TermuxFileIntents.RELEASE_ACTION) return
        val token = intent.getStringExtra(TermuxFileIntents.LEASE_EXTRA) ?: return
        TermuxFileBrokers.get(context.applicationContext).release(token)
    }
}
