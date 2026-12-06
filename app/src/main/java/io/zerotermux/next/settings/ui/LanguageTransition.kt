package io.zerotermux.next.settings.ui

import kotlinx.coroutines.launch
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import io.zerotermux.next.settings.AppLanguage
import io.zerotermux.next.settings.data.AppLanguages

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
