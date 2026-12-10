package dev.zerotermux.plugins.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONObject

/** Where plugin files and their writable data live under the app's files directory. */
internal object PluginDirs {
    const val ROOT = "plugins"
    const val DATA = "plugin-data"
}

/**
 * The per-plugin choices the user made: enabled or not, and which environments the plugin
 * applies to. Kept apart from [dev.zerotermux.plugins.PluginInstall] because the saved
 * form does not carry the version — the installed manifest always is the version of record.
 */
internal data class SavedPluginState(
    val enabled: Boolean,
    /** null means the plugin applies to every environment it supports. */
    val environments: Set<Long>?,
)

/**
 * Where [PluginStore] persists plugin state and terminal style selections. Behind an
 * interface so unit tests can run the store without Android.
 */
internal interface PluginStateStore {
    fun readStates(): Map<String, SavedPluginState>
    fun writeStates(states: Map<String, SavedPluginState>)

    /** Content hash recorded at install, per plugin id and version directory name. */
    fun readIntegrity(): Map<String, Map<String, String>>
    fun writeIntegrity(integrity: Map<String, Map<String, String>>)

    /** The stored selection key ("<plugin id>/<contribution id>") for [key], or null for the default. */
    fun readSelection(key: String): String?
    fun writeSelection(key: String, value: String?)

    /** A stored on/off choice for [key]; null when the user never touched it. */
    fun readToggle(key: String): Boolean?
    fun writeToggle(key: String, value: Boolean?)
}

internal class SharedPluginStateStore(
    private val preferences: SharedPreferences,
) : PluginStateStore {
    override fun readStates(): Map<String, SavedPluginState> {
        val json = preferences.getString(STATES_KEY, null) ?: return emptyMap()
        val record = runCatching { JSONObject(json) }.getOrNull() ?: return emptyMap()
        val states = mutableMapOf<String, SavedPluginState>()
        val ids = record.keys()
        while (ids.hasNext()) {
            val id = ids.next()
            val entry = record.optJSONObject(id) ?: continue
            val environments = entry.optJSONArray("env")?.let { list ->
                runCatching {
                    (0 until list.length()).map { list.getLong(it) }.toSet()
                }.getOrNull()
            }
            states[id] = SavedPluginState(
                enabled = entry.optBoolean("enabled", true),
                environments = environments?.takeIf { it.isNotEmpty() },
            )
        }
        return states
    }

    override fun writeStates(states: Map<String, SavedPluginState>) {
        val record = JSONObject()
        for ((id, state) in states) {
            record.put(
                id,
                JSONObject()
                    .put("enabled", state.enabled)
                    .put("env", state.environments?.let { ids ->
                        JSONArray(ids.sorted().map { it.toString() })
                    } ?: JSONObject.NULL),
            )
        }
        preferences.edit { putString(STATES_KEY, record.toString()) }
    }

    override fun readIntegrity(): Map<String, Map<String, String>> {
        val json = preferences.getString(INTEGRITY_KEY, null) ?: return emptyMap()
        val record = runCatching { JSONObject(json) }.getOrNull() ?: return emptyMap()
        val result = mutableMapOf<String, Map<String, String>>()
        val ids = record.keys()
        while (ids.hasNext()) {
            val id = ids.next()
            val versions = record.optJSONObject(id) ?: continue
            val hashes = mutableMapOf<String, String>()
            val keys = versions.keys()
            while (keys.hasNext()) {
                val version = keys.next()
                versions.optString(version).takeIf { it.isNotEmpty() }?.let { hashes[version] = it }
            }
            if (hashes.isNotEmpty()) result[id] = hashes
        }
        return result
    }

    override fun writeIntegrity(integrity: Map<String, Map<String, String>>) {
        val record = JSONObject()
        for ((id, versions) in integrity) {
            record.put(
                id,
                JSONObject().apply {
                    for ((version, hash) in versions) put(version, hash)
                },
            )
        }
        preferences.edit { putString(INTEGRITY_KEY, record.toString()) }
    }

    override fun readSelection(key: String): String? = preferences.getString("style_$key", null)

    override fun writeSelection(key: String, value: String?) {
        preferences.edit {
            if (value == null) remove("style_$key") else putString("style_$key", value)
        }
    }

    override fun readToggle(key: String): Boolean? =
        if (preferences.contains("toggle_$key")) preferences.getBoolean("toggle_$key", true) else null

    override fun writeToggle(key: String, value: Boolean?) {
        preferences.edit {
            if (value == null) remove("toggle_$key") else putBoolean("toggle_$key", value)
        }
    }

    private companion object {
        const val STATES_KEY = "plugin_states"
        const val INTEGRITY_KEY = "plugin_integrity"
    }
}
