package io.zerotermux.next.settings.ui

import kotlinx.coroutines.launch
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import android.content.Intent
import android.app.Activity
import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import androidx.core.content.edit
import java.util.Locale
import io.zerotermux.next.MainActivity
import io.zerotermux.next.R

/** The app's own language choice. System follows the device language. */
internal enum class AppLanguage(val tag: String?, val label: Int) {
    System(null, R.string.language_system),
    Chinese("zh-CN", R.string.language_chinese),
    English("en", R.string.language_english),
}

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

/** Switches the language with a crossfade from the old screen to the new one. */
internal val LocalLanguageSwitcher = androidx.compose.runtime.staticCompositionLocalOf<(AppLanguage) -> Unit> {
    error("LanguageTransition is missing")
}

/**
 * On Android 13+ the activity handles the locale change itself (configChanges), so nothing is
 * recreated: the current frame is captured, laid over the screen, and faded out once the new
 * language has been drawn underneath.
 */
@androidx.compose.runtime.Composable
internal fun LanguageTransition(content: @androidx.compose.runtime.Composable () -> Unit) {
    val layer = androidx.compose.ui.graphics.rememberGraphicsLayer()
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val activity = requireNotNull(androidx.activity.compose.LocalActivity.current)
    val locales = androidx.compose.ui.platform.LocalConfiguration.current.locales
    var cover by androidx.compose.runtime.remember {
        androidx.compose.runtime.mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null)
    }
    val coverAlpha = androidx.compose.runtime.remember { androidx.compose.animation.core.Animatable(1f) }
    val switch: (AppLanguage) -> Unit = { language ->
        scope.launch {
            cover = layer.toImageBitmap()
            coverAlpha.snapTo(1f)
            AppLanguages.set(activity, language)
        }
    }
    androidx.compose.runtime.LaunchedEffect(locales) {
        if (cover != null) {
            coverAlpha.animateTo(0f, androidx.compose.animation.core.tween(LANGUAGE_FADE_MS))
            cover = null
        }
    }
    androidx.compose.foundation.layout.Box(
        androidx.compose.ui.Modifier.drawWithContent {
            layer.record { this@drawWithContent.drawContent() }
            drawLayer(layer)
        },
    ) {
        androidx.compose.runtime.CompositionLocalProvider(LocalLanguageSwitcher provides switch) { content() }
        cover?.let { image ->
            androidx.compose.foundation.Image(
                bitmap = image,
                contentDescription = null,
                modifier = androidx.compose.ui.Modifier.matchParentSize()
                    .graphicsLayer { alpha = coverAlpha.value },
            )
        }
    }
}

private const val LANGUAGE_FADE_MS = 400
