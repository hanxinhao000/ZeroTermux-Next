package io.zerotermux.next.ssh.data

import android.content.SharedPreferences
import androidx.core.content.edit

/** String storage the key store persists through, so JVM tests can substitute memory for preferences. */
internal interface KeyValueStorage {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun remove(key: String)
}

internal class PreferencesKeyValueStorage(private val preferences: SharedPreferences) : KeyValueStorage {
    override fun getString(key: String): String? = preferences.getString(key, null)

    override fun putString(key: String, value: String) {
        preferences.edit { putString(key, value) }
    }

    override fun remove(key: String) {
        preferences.edit { remove(key) }
    }
}
