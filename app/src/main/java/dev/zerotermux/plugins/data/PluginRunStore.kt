package dev.zerotermux.plugins.data

import android.content.Context

/**
 * The SharedPreferences backing of the app-level plugin run registry (doc/plugins.md,
 * protocol 2 `run`): the encoded run records and the id counter. The registry itself lives
 * in the app layer; this store only persists what it hands over.
 */
internal class PluginRunStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadRuns(): String? = prefs.getString(KEY_RUNS, null)

    fun nextId(): Int = prefs.getInt(KEY_NEXT_ID, 0)

    fun save(runsJson: String, nextId: Int) {
        prefs.edit().putString(KEY_RUNS, runsJson).putInt(KEY_NEXT_ID, nextId).apply()
    }

    private companion object {
        const val PREFS_NAME = "plugin-runs"
        const val KEY_RUNS = "runs"
        const val KEY_NEXT_ID = "nextId"
    }
}
