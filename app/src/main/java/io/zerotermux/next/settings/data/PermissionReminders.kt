package io.zerotermux.next.settings.data

import android.content.Context
import androidx.core.content.edit
import io.zerotermux.next.settings.AppPermission

/** Home reminder choices: permissions the person chose not to be reminded about again. */
internal object PermissionReminders {
    private const val PREFERENCES = "permissions"
    private const val KEY = "dismissed"

    fun dismissed(context: Context): Set<String> =
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getStringSet(KEY, emptySet()).orEmpty()

    fun dismiss(context: Context, permissions: Collection<AppPermission>) {
        val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        preferences.edit { putStringSet(KEY, dismissed(context) + permissions.map { it.name }) }
    }
}
