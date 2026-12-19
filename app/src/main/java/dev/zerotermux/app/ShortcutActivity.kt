package dev.zerotermux.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import dev.zerotermux.MainActivity
import dev.zerotermux.common.RepairMode

/**
 * The launcher can invoke this private activity through the system shortcut API. Resolve the
 * action here and forward only the single-use token to the exported activity.
 */
internal class ShortcutActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val request = parseShortcut(intent)
        if (request == null) {
            finish()
            return
        }
        // The repair decision lands before MainActivity — and before anything else in
        // the process can build the backends that read it.
        RepairMode.followShortcut(request.action == ShortcutAction.Repair)
        val forward = Intent(this, MainActivity::class.java).apply {
            putExtra(ShortcutHandoff.EXTRA_TOKEN, ShortcutHandoff.issue(request))
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(forward)
        finish()
    }

    private fun parseShortcut(intent: Intent): ShortcutRequest? {
        val action = ShortcutAction.entries.firstOrNull { it.action == intent.action } ?: return null
        val environmentId = ShortcutRequest.EXTRA_ENVIRONMENT_ID
        return ShortcutRequest(
            action = action,
            environmentId = if (intent.hasExtra(environmentId)) intent.getLongExtra(environmentId, -1L) else null,
            hostId = intent.getStringExtra(ShortcutRequest.EXTRA_HOST_ID),
        )
    }
}
