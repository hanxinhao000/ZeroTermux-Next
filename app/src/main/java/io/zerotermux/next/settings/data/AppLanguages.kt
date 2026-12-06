package io.zerotermux.next.settings.data

import android.app.Activity
import android.app.LocaleManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import androidx.core.content.edit
import java.util.Locale
import io.zerotermux.next.MainActivity
import io.zerotermux.next.settings.AppLanguage

/**
 * Android 13 and later keep the choice in the system's per-app language setting, so it also shows
 * under the system's app languages. Earlier versions keep it in the app's preferences and apply it
 * when the activity's context is created.
 */
internal object AppLanguages {
    private const val PREFERENCES = "language"
    private const val KEY = "tag"

    fun current(context: Context): AppLanguage {
        val tag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.getSystemService(LocaleManager::class.java).applicationLocales
                .takeIf { !it.isEmpty }?.get(0)?.toLanguageTag()
        } else {
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getString(KEY, null)
        }
        return AppLanguage.entries.firstOrNull { it.tag != null && tag != null && tag.startsWith(it.tag.substringBefore('-')) }
            ?: AppLanguage.System
    }

    fun set(activity: Activity, language: AppLanguage) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // The system recreates the activity with the new language.
            activity.getSystemService(LocaleManager::class.java).applicationLocales =
                language.tag?.let { LocaleList.forLanguageTags(it) } ?: LocaleList.getEmptyLocaleList()
        } else {
            // Before Android 13 the locale only applies to a new activity; open it with a crossfade.
            activity.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit { putString(KEY, language.tag) }
            activity.finish()
            activity.startActivity(Intent(activity, MainActivity::class.java))
            @Suppress("DEPRECATION")
            activity.overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
        }
    }

    /** Before Android 13: wraps the base context with the stored language. */
    fun wrap(base: Context): Context {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return base
        val tag = base.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getString(KEY, null) ?: return base
        val configuration = Configuration(base.resources.configuration)
        configuration.setLocales(LocaleList(Locale.forLanguageTag(tag)))
        return base.createConfigurationContext(configuration)
    }
}
