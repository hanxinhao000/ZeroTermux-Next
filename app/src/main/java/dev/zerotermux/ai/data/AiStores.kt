package dev.zerotermux.ai.data

import android.content.Context

/**
 * The process's one AI key store and settings store over the `ai` preferences file. The phone's
 * pages and the MCP / remote web backend read and write through the same two objects, so a
 * change made in one shows in the other.
 */
internal object AiStores {
    @Volatile
    private var keysInstance: AiKeyStore? = null

    @Volatile
    private var settingsInstance: AiSettingsStore? = null

    fun keys(context: Context): AiKeyStore {
        keysInstance?.let { return it }
        return synchronized(this) {
            keysInstance ?: AiKeyStore(
                context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE),
            ).also { keysInstance = it }
        }
    }

    fun settings(context: Context): AiSettingsStore {
        settingsInstance?.let { return it }
        val app = context.applicationContext
        return synchronized(this) {
            settingsInstance ?: AiSettingsStore(
                app.getSharedPreferences(PREFS, Context.MODE_PRIVATE),
                keys(app),
            ).also { settingsInstance = it }
        }
    }

    private const val PREFS = AiKeyStore.PREFERENCES_NAME
}
