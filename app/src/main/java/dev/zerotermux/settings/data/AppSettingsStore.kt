package dev.zerotermux.settings.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import dev.zerotermux.common.MotionScale
import dev.zerotermux.common.ThemeColor
import dev.zerotermux.common.ThemeMode
import dev.zerotermux.common.supportsSystemColors
import dev.zerotermux.settings.AppearanceSettings
import dev.zerotermux.settings.Destination
import dev.zerotermux.settings.HomeDisplaySettings
import dev.zerotermux.settings.NavigationSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The settings the "appearance" preferences file holds beyond onboarding: appearance,
 * navigation, motion scale and the terminal's vibration and gesture switches. The view
 * model edits them for the settings pages and the sync engine reads them for
 * `config.json`, so they live in one process-wide store — a second reader building its
 * own copy would drift the moment either side saves.
 */
internal class AppSettingsStore(private val preferences: SharedPreferences) {
    private val appearanceState = MutableStateFlow(readAppearance())
    val appearance: StateFlow<AppearanceSettings> = appearanceState.asStateFlow()

    /** How long transitions run, from the Interface and behavior page; kept on this device. */
    private val motionScaleState = MutableStateFlow(
        preferences.getFloat(KEY_MOTION_SCALE, 1f).takeIf { it in MotionScale.CHOICES } ?: 1f,
    ).also { MotionScale.factor = it.value }
    val motionScale: StateFlow<Float> = motionScaleState.asStateFlow()

    /** Whether terminal BEL triggers light haptic feedback; kept on this device. */
    private val bellVibrateState = MutableStateFlow(preferences.getBoolean(KEY_BELL_VIBRATE, true))
    val bellVibrate: StateFlow<Boolean> = bellVibrateState.asStateFlow()

    /** Whether tapping terminal extra keys triggers light haptic feedback; kept on this device. */
    private val keyVibrateState = MutableStateFlow(preferences.getBoolean(KEY_KEY_VIBRATE, true))
    val keyVibrate: StateFlow<Boolean> = keyVibrateState.asStateFlow()

    /** Whether optional terminal gesture mode (swipe up/down for arrows, double-tap for Tab) is enabled. */
    private val gestureModeState = MutableStateFlow(preferences.getBoolean(KEY_GESTURE_MODE, false))
    val gestureMode: StateFlow<Boolean> = gestureModeState.asStateFlow()

    /** Whether a double tap on the terminal hides the top bar instead of selecting a word; kept on this device like the other terminal switches. */
    private val doubleTapChromeState = MutableStateFlow(preferences.getBoolean(KEY_DOUBLE_TAP_CHROME, false))
    val doubleTapChrome: StateFlow<Boolean> = doubleTapChromeState.asStateFlow()

    private val navigationState = MutableStateFlow(readNavigation())
    val navigation: StateFlow<NavigationSettings> = navigationState.asStateFlow()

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

    fun setMotionScale(factor: Float) {
        motionScaleState.value = factor
        MotionScale.factor = factor
        preferences.edit { putFloat(KEY_MOTION_SCALE, factor) }
    }

    fun setBellVibrate(enabled: Boolean) {
        bellVibrateState.value = enabled
        preferences.edit { putBoolean(KEY_BELL_VIBRATE, enabled) }
    }

    fun setKeyVibrate(enabled: Boolean) {
        keyVibrateState.value = enabled
        preferences.edit { putBoolean(KEY_KEY_VIBRATE, enabled) }
    }

    fun setGestureMode(enabled: Boolean) {
        gestureModeState.value = enabled
        preferences.edit { putBoolean(KEY_GESTURE_MODE, enabled) }
    }

    fun setDoubleTapChrome(enabled: Boolean) {
        doubleTapChromeState.value = enabled
        preferences.edit { putBoolean(KEY_DOUBLE_TAP_CHROME, enabled) }
    }

    private fun readAppearance(): AppearanceSettings {
        val savedMode = preferences.getString("mode", null)
        val savedColor = preferences.getString("color", null)
        return AppearanceSettings(
            mode = ThemeMode.entries.firstOrNull { it.name == savedMode } ?: ThemeMode.System,
            color = ThemeColor.entries.firstOrNull {
                it.name == savedColor && (it != ThemeColor.System || supportsSystemColors)
            } ?: if (supportsSystemColors) ThemeColor.System else ThemeColor.Blue,
        )
    }

    private fun readNavigation(): NavigationSettings = NavigationSettings(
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
    )

    private companion object {
        const val KEY_MOTION_SCALE = "motion_scale"
        const val KEY_BELL_VIBRATE = "terminal_bell_vibrate"
        const val KEY_KEY_VIBRATE = "terminal_key_vibrate"
        const val KEY_GESTURE_MODE = "terminal_gesture_mode"
        const val KEY_DOUBLE_TAP_CHROME = "terminal_double_tap_chrome"
    }
}

/**
 * The process-wide [AppSettingsStore]: the view model's settings pages and the sync
 * engine's `config.json` sections share it, so a save from either side is what the
 * other reads.
 */
internal object AppSettings {
    @Volatile
    private var instance: AppSettingsStore? = null

    fun store(context: Context): AppSettingsStore =
        instance ?: synchronized(this) {
            instance ?: AppSettingsStore(
                context.applicationContext.getSharedPreferences("appearance", Context.MODE_PRIVATE),
            ).also { instance = it }
        }
}
