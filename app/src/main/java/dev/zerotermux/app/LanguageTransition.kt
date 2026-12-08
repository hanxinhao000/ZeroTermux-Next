package dev.zerotermux.app

import kotlinx.coroutines.launch
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import dev.zerotermux.settings.AppLanguage
import dev.zerotermux.settings.data.AppLanguages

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
        // Picking the language already shown would leave a cover that nothing ever fades out.
        if (language != AppLanguages.current(activity)) {
            // The cover only earns its keep when the displayed language changes; when it does
            // not, configuration.locales may stay equal, LaunchedEffect(locales) never runs and
            // the cover would stay up forever.
            val deviceTag = android.os.LocaleList.getDefault().get(0)?.toLanguageTag()
            val changesDisplay = AppLanguages.displayLanguage(language, deviceTag) !=
                AppLanguages.languageOf(locales.get(0)?.toLanguageTag())
            if (changesDisplay) {
                scope.launch {
                    cover = layer.toImageBitmap()
                    coverAlpha.snapTo(1f)
                    AppLanguages.set(activity, language)
                }
            } else {
                AppLanguages.set(activity, language)
            }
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
