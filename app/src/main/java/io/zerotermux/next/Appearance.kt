package io.zerotermux.next

import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.TextStyle
import androidx.compose.material3.Typography
import android.app.Application
import android.content.Context
import android.os.Build
import androidx.core.content.edit
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.core.graphics.ColorUtils
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal enum class ThemeMode { System, Light, Dark }
internal enum class ThemeColor { System, Blue, Green, Terracotta }
internal const val SHORT_UI_TRANSITION_MS = 150

internal data class AppearanceSettings(val mode: ThemeMode, val color: ThemeColor)

internal data class HomeDisplaySettings(
    val showLocal: Boolean,
    val showSsh: Boolean,
    val sshFirst: Boolean,
)

internal data class NavigationSettings(val startPage: Destination, val home: HomeDisplaySettings)

internal val supportsSystemColors: Boolean
    get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

internal class PrototypeViewModel(application: Application) : AndroidViewModel(application) {
    val backend: EnvironmentBackend = MockEnvironmentBackend(
        application.getSharedPreferences("mock_environments", Context.MODE_PRIVATE),
    )
    val ssh = MockSshBackend(
        application.getSharedPreferences("mock_ssh", Context.MODE_PRIVATE),
        showExamples = backend.snapshot.value.showExamples,
    )
    val plugins = PluginStore(showExamples = backend.snapshot.value.showExamples)
    val sshKeys = SshKeyStore(
        application.getSharedPreferences("ssh_keys", Context.MODE_PRIVATE),
        showExamples = backend.snapshot.value.showExamples,
    )
    val sync = LocalSyncSettings(application.getSharedPreferences("sync_config", Context.MODE_PRIVATE))

    private val preferences = application.getSharedPreferences("appearance", Context.MODE_PRIVATE)
    private val savedMode = preferences.getString("mode", null)
    private val savedColor = preferences.getString("color", null)
    private val appearanceState = MutableStateFlow(
        AppearanceSettings(
            mode = ThemeMode.entries.firstOrNull { it.name == savedMode } ?: ThemeMode.System,
            color = ThemeColor.entries.firstOrNull {
                it.name == savedColor && (it != ThemeColor.System || supportsSystemColors)
            } ?: if (supportsSystemColors) ThemeColor.System else ThemeColor.Blue,
        ),
    )
    val appearance = appearanceState.asStateFlow()
    private val navigationState = MutableStateFlow(
        NavigationSettings(
            startPage = Destination.entries.firstOrNull {
                it.name == preferences.getString("start_page", null)
            } ?: Destination.Environments,
            home = HomeDisplaySettings(
                // Older saves could hide both groups; one group always stays visible now.
                showLocal = preferences.getBoolean("home_local", true) ||
                    !preferences.getBoolean("home_ssh", true),
                showSsh = preferences.getBoolean("home_ssh", true),
                sshFirst = preferences.getBoolean("home_ssh_first", false),
            ),
        ),
    )
    val navigation = navigationState.asStateFlow()

    fun setAppearance(settings: AppearanceSettings) {
        appearanceState.value = settings
        preferences.edit {
            putString("mode", settings.mode.name)
            putString("color", settings.color.name)
        }
    }

    fun setNavigation(settings: NavigationSettings) {
        navigationState.value = settings
        preferences.edit {
            putString("start_page", settings.startPage.name)
            putBoolean("home_local", settings.home.showLocal)
            putBoolean("home_ssh", settings.home.showSsh)
            putBoolean("home_ssh_first", settings.home.sshFirst)
        }
    }

    /** One switch for all example data: environments, sessions, SSH hosts and plugins. */
    fun setExamples(show: Boolean) {
        backend.resetExamples(show)
        ssh.setExamples(show)
        plugins.setExamples(show)
        sshKeys.setExamples(show)
    }

    /** Deleting a key also clears it from the hosts and the SFTP sync that used it. */
    fun deleteKey(id: String) {
        sshKeys.delete(id)
        ssh.forgetKey(id)
        sync.configuration.value?.takeIf { it.authentication.keyId == id }?.let {
            sync.save(it.copy(authentication = it.authentication.copy(keyId = null)))
        }
    }

    fun start(id: Long) {
        viewModelScope.launch { backend.start(id) }
    }

    /** Set from a launcher shortcut's intent; the app performs it once and clears it. */
    val shortcutRequest = MutableStateFlow<ShortcutAction?>(null)
}

/** One HSL color; hue in degrees, saturation and lightness 0..1. */
private fun hsl(hue: Float, saturation: Float, lightness: Float) =
    Color(ColorUtils.HSLToColor(floatArrayOf(hue, saturation, lightness)))

/**
 * Builds a whole scheme from the theme color's hue, so the background and every surface carry the
 * chosen color, not only buttons. Neutrals keep a low saturation of the same hue, as Material 3 does.
 */
private fun tonalScheme(hue: Float, primary: Color, onPrimary: Color, dark: Boolean): ColorScheme =
    if (dark) {
        darkColorScheme(
            primary = primary,
            onPrimary = onPrimary,
            secondaryContainer = hsl(hue, 0.20f, 0.27f),
            onSecondaryContainer = hsl(hue, 0.45f, 0.89f),
            background = hsl(hue, 0.14f, 0.075f),
            surface = hsl(hue, 0.14f, 0.075f),
            surfaceContainerLow = hsl(hue, 0.12f, 0.11f),
            surfaceContainer = hsl(hue, 0.12f, 0.13f),
            surfaceContainerHigh = hsl(hue, 0.11f, 0.165f),
            surfaceContainerHighest = hsl(hue, 0.10f, 0.20f),
            onSurface = hsl(hue, 0.14f, 0.90f),
            onSurfaceVariant = hsl(hue, 0.09f, 0.79f),
            outline = hsl(hue, 0.06f, 0.56f),
            outlineVariant = hsl(hue, 0.08f, 0.29f),
        )
    } else {
        lightColorScheme(
            primary = primary,
            onPrimary = onPrimary,
            secondaryContainer = hsl(hue, 0.42f, 0.90f),
            onSecondaryContainer = hsl(hue, 0.35f, 0.12f),
            background = hsl(hue, 0.45f, 0.985f),
            surface = hsl(hue, 0.45f, 0.985f),
            surfaceContainerLow = hsl(hue, 0.30f, 0.955f),
            surfaceContainer = hsl(hue, 0.26f, 0.935f),
            surfaceContainerHigh = hsl(hue, 0.22f, 0.915f),
            surfaceContainerHighest = hsl(hue, 0.20f, 0.895f),
            onSurface = hsl(hue, 0.12f, 0.11f),
            onSurfaceVariant = hsl(hue, 0.08f, 0.29f),
            outline = hsl(hue, 0.06f, 0.46f),
            outlineVariant = hsl(hue, 0.10f, 0.80f),
        )
    }

internal fun appearanceColorScheme(context: Context, color: ThemeColor, dark: Boolean): ColorScheme = when (color) {
    ThemeColor.System -> when {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S -> appearanceColorScheme(context, ThemeColor.Blue, dark)
        dark -> dynamicDarkColorScheme(context)
        else -> dynamicLightColorScheme(context)
    }
    ThemeColor.Blue -> if (dark) tonalScheme(218f, Color(0xFFA9C7FF), Color(0xFF12315D), true)
        else tonalScheme(218f, Color(0xFF405F91), Color.White, false)
    ThemeColor.Green -> if (dark) tonalScheme(122f, Color(0xFFA0D39E), Color(0xFF093811), true)
        else tonalScheme(122f, Color(0xFF33683A), Color.White, false)
    ThemeColor.Terracotta -> if (dark) tonalScheme(16f, Color(0xFFFFB59D), Color(0xFF4C2417), true)
        else tonalScheme(16f, Color(0xFF8D4733), Color.White, false)
}

@Composable
internal fun ZeroTermuxTheme(color: ThemeColor, dark: Boolean, content: @Composable () -> Unit) {
    val target = appearanceColorScheme(LocalContext.current, color, dark)
    MaterialTheme(colorScheme = animatedAppearance(target), typography = PhraseTypography, content = content)
}

/**
 * Every color role moves together, so a mode or theme change never shows some surfaces jumping
 * while others fade; text and its background always travel in step.
 */
@Composable
private fun animatedAppearance(target: ColorScheme): ColorScheme = target.copy(
    primary = animateSchemeColor(target.primary),
    onPrimary = animateSchemeColor(target.onPrimary),
    primaryContainer = animateSchemeColor(target.primaryContainer),
    onPrimaryContainer = animateSchemeColor(target.onPrimaryContainer),
    inversePrimary = animateSchemeColor(target.inversePrimary),
    secondary = animateSchemeColor(target.secondary),
    onSecondary = animateSchemeColor(target.onSecondary),
    secondaryContainer = animateSchemeColor(target.secondaryContainer),
    onSecondaryContainer = animateSchemeColor(target.onSecondaryContainer),
    tertiary = animateSchemeColor(target.tertiary),
    onTertiary = animateSchemeColor(target.onTertiary),
    tertiaryContainer = animateSchemeColor(target.tertiaryContainer),
    onTertiaryContainer = animateSchemeColor(target.onTertiaryContainer),
    background = animateSchemeColor(target.background),
    onBackground = animateSchemeColor(target.onBackground),
    surface = animateSchemeColor(target.surface),
    onSurface = animateSchemeColor(target.onSurface),
    surfaceVariant = animateSchemeColor(target.surfaceVariant),
    onSurfaceVariant = animateSchemeColor(target.onSurfaceVariant),
    surfaceTint = animateSchemeColor(target.surfaceTint),
    inverseSurface = animateSchemeColor(target.inverseSurface),
    inverseOnSurface = animateSchemeColor(target.inverseOnSurface),
    error = animateSchemeColor(target.error),
    onError = animateSchemeColor(target.onError),
    errorContainer = animateSchemeColor(target.errorContainer),
    onErrorContainer = animateSchemeColor(target.onErrorContainer),
    outline = animateSchemeColor(target.outline),
    outlineVariant = animateSchemeColor(target.outlineVariant),
    scrim = animateSchemeColor(target.scrim),
    surfaceBright = animateSchemeColor(target.surfaceBright),
    surfaceContainer = animateSchemeColor(target.surfaceContainer),
    surfaceContainerHigh = animateSchemeColor(target.surfaceContainerHigh),
    surfaceContainerHighest = animateSchemeColor(target.surfaceContainerHighest),
    surfaceContainerLow = animateSchemeColor(target.surfaceContainerLow),
    surfaceContainerLowest = animateSchemeColor(target.surfaceContainerLowest),
    surfaceDim = animateSchemeColor(target.surfaceDim),
)

@Composable
private fun animateSchemeColor(target: Color): Color =
    animateColorAsState(target, animationSpec = tween(SHORT_UI_TRANSITION_MS)).value

/**
 * Chinese may break between any two characters; phrase breaking (Android 13+) keeps words such as
 * 发行版 or 未开放 on one line and wraps between words instead.
 */
private val PhraseLineBreak = LineBreak.Paragraph.copy(wordBreak = LineBreak.WordBreak.Phrase)

private fun TextStyle.phrase() = copy(lineBreak = PhraseLineBreak)

private val PhraseTypography = Typography().let { base ->
    base.copy(
        displayLarge = base.displayLarge.phrase(), displayMedium = base.displayMedium.phrase(),
        displaySmall = base.displaySmall.phrase(), headlineLarge = base.headlineLarge.phrase(),
        headlineMedium = base.headlineMedium.phrase(), headlineSmall = base.headlineSmall.phrase(),
        titleLarge = base.titleLarge.phrase(), titleMedium = base.titleMedium.phrase(),
        titleSmall = base.titleSmall.phrase(), bodyLarge = base.bodyLarge.phrase(),
        bodyMedium = base.bodyMedium.phrase(), bodySmall = base.bodySmall.phrase(),
        labelLarge = base.labelLarge.phrase(), labelMedium = base.labelMedium.phrase(),
        labelSmall = base.labelSmall.phrase(),
    )
}
