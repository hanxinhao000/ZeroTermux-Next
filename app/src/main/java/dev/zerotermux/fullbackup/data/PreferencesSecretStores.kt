package dev.zerotermux.fullbackup.data

import android.content.Context
import android.content.SharedPreferences

/** Opens the app's preferences files as [SecretStore]s, so the app layer never touches them. */
internal class PreferencesSecretStores(context: Context) {
    private val app = context.applicationContext

    fun open(name: String): SecretStore =
        PreferencesSecretStore(app.getSharedPreferences(name, Context.MODE_PRIVATE))
}

internal class PreferencesSecretStore(private val preferences: SharedPreferences) : SecretStore {
    override fun keys(): Set<String> =
        preferences.all.filterValues { it is String }.keys

    override fun get(key: String): String? = preferences.getString(key, null)

    // commit(), not apply(): the import restarts the app right after, and an asynchronous write
    // could be lost with the process.
    override fun commit(key: String, value: String): Boolean =
        preferences.edit().putString(key, value).commit()
}
