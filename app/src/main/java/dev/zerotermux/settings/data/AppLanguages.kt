package dev.zerotermux.settings.data

import android.app.Activity
import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import androidx.core.content.edit
import java.util.Locale
import dev.zerotermux.settings.AppLanguage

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
            // configChanges keeps the activity and its ViewModel; LanguageTransition covers the swap.
            activity.getSystemService(LocaleManager::class.java).applicationLocales =
                language.tag?.let { LocaleList.forLanguageTags(it) } ?: LocaleList.getEmptyLocaleList()
        } else {
            // Before Android 13 the language only applies to a new context. recreate() keeps the
            // activity's ViewModel; finish()+startActivity would drop it with the activity.
            activity.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit { putString(KEY, language.tag) }
            activity.recreate()
        }
    }

    /**
     * Applies a synced language choice without the activity restart [set] performs: on Android
     * 13+ the system recreates activities itself; earlier versions pick it up on next launch.
     */
    fun apply(context: Context, language: AppLanguage) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.getSystemService(LocaleManager::class.java).applicationLocales =
                language.tag?.let { LocaleList.forLanguageTags(it) } ?: LocaleList.getEmptyLocaleList()
        } else {
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit { putString(KEY, language.tag) }
        }
    }

    /**
     * The BCP 47 tag of the language the interface shows: the per-app pick on Android 13+,
     * the stored pick before that, and the device language when the choice is System or
     * nothing was ever picked. Plugin requests carry it as `locale`.
     */
    fun uiLocaleTag(context: Context): String {
        val tag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.getSystemService(LocaleManager::class.java).applicationLocales
                .takeIf { !it.isEmpty }?.get(0)?.toLanguageTag()
                ?: LocaleList.getDefault().takeIf { !it.isEmpty }?.get(0)?.toLanguageTag()
        } else {
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getString(KEY, null)
        }
        return tag ?: Locale.getDefault().toLanguageTag()
    }

    /** The language [tag] resolves to; empty when there is no tag to read. */
    fun languageOf(tag: String?): String =
        tag?.let { Locale.forLanguageTag(it).language }.orEmpty()

    /**
     * The language the interface will show after [set] with [language]: the pick's own language,
     * or for System the device's. Picks that resolve to the same language change no text, so the
     * language-switch cover is only needed when this differs from the current display language.
     */
    fun displayLanguage(language: AppLanguage, deviceLanguageTag: String?): String =
        languageOf(language.tag ?: deviceLanguageTag)

    /** Before Android 13: wraps the base context with the stored language. */
    fun wrap(base: Context): Context {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return base
        val tag = base.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getString(KEY, null) ?: return base
        val configuration = Configuration(base.resources.configuration)
        configuration.setLocales(LocaleList(Locale.forLanguageTag(tag)))
        return base.createConfigurationContext(configuration)
    }
}
