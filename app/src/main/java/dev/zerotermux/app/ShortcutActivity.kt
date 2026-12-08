package dev.zerotermux.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import dev.zerotermux.MainActivity

/**
 * Launcher shortcuts point here instead of MainActivity so their custom actions stay unreachable
 * from other apps: this activity is not exported, and a shortcut's pending intent runs with this
 * app's identity. It only forwards the request and finishes.
 */
internal class ShortcutActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val forward = Intent(this, MainActivity::class.java).apply {
            action = intent.action
            putExtras(intent)
            putExtra(ShortcutRequest.EXTRA_FROM_SHORTCUT, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(forward)
        finish()
    }
}
