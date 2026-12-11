package dev.zerotermux

import dev.zerotermux.common.HoldUntilEnd
import dev.zerotermux.common.LocalSystemBarsDark
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.CompositionLocalProvider
import dev.zerotermux.common.PAGE_TRANSITION_MS
import dev.zerotermux.app.Onboarding
import androidx.compose.animation.togetherWith
import androidx.compose.animation.fadeOut
import androidx.compose.animation.fadeIn
import androidx.compose.animation.core.tween
import androidx.compose.animation.AnimatedContent
import android.content.Context
import android.content.Intent
import androidx.compose.runtime.getValue
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.SideEffect
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zerotermux.app.PrototypeViewModel
import dev.zerotermux.app.ShortcutAction
import dev.zerotermux.app.ShortcutHandoff
import dev.zerotermux.app.ShortcutRequest
import dev.zerotermux.app.ZeroTermuxApp
import dev.zerotermux.common.RepairMode
import dev.zerotermux.common.ThemeMode
import dev.zerotermux.common.ZeroTermuxTheme
import dev.zerotermux.settings.data.AppLanguages
import dev.zerotermux.app.LanguageTransition

class MainActivity : ComponentActivity() {
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val request = consumeShortcut(intent) ?: return
        // A repair launch on a warm start cannot rebuild the backends; the plugin
        // store toggles at runtime instead, driven by the app layer.
        ViewModelProvider(this)[PrototypeViewModel::class.java].shortcutRequest.value = request
    }

    private fun consumeShortcut(intent: Intent): ShortcutRequest? {
        // Recents can redeliver an old launch. Only a new, authenticated handoff may change state.
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return null
        val request = ShortcutHandoff.consume(intent.getStringExtra(ShortcutHandoff.EXTRA_TOKEN))
            ?: return null
        RepairMode.requested = request.action == ShortcutAction.Repair
        return request
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLanguages.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Must precede the view model: it builds the backends that read the flag.
        val request = consumeShortcut(intent)
        val model = ViewModelProvider(this)[PrototypeViewModel::class.java]
        request?.let { model.shortcutRequest.value = it }
        val isDebugBuild = BuildConfig.SAMPLE_TOOLS
        setContent {
            val snapshot by model.backend.snapshot.collectAsStateWithLifecycle()
            val appearance by model.appearance.collectAsStateWithLifecycle()
            val ssh by model.ssh.snapshot.collectAsStateWithLifecycle()
            val navigation by model.navigation.collectAsStateWithLifecycle()
            val sync by model.sync.configuration.collectAsStateWithLifecycle()
            val onboarded by model.onboarded.collectAsStateWithLifecycle()
            val dark = when (appearance.mode) {
                ThemeMode.System -> isSystemInDarkTheme()
                ThemeMode.Light -> false
                ThemeMode.Dark -> true
            }
            // A page drawing under the bars in its own colors, such as a terminal page following
            // its colors, decides the icons' brightness while it is shown.
            val systemBars = remember { mutableStateOf<Boolean?>(null) }
            val barsDark = systemBars.value ?: dark
            SideEffect {
                val transparent = android.graphics.Color.TRANSPARENT
                val barStyle = if (barsDark) {
                    SystemBarStyle.dark(transparent)
                } else {
                    SystemBarStyle.light(transparent, android.graphics.Color.BLACK)
                }
                enableEdgeToEdge(statusBarStyle = barStyle, navigationBarStyle = barStyle)
            }
            CompositionLocalProvider(LocalSystemBarsDark provides systemBars) {
                ZeroTermuxTheme(appearance.color, dark) {
                    LanguageTransition {
                        AnimatedContent(
                            targetState = onboarded,
                            // The app fades in over the last onboarding step, which stays opaque beneath:
                            // fading both at once left the screen half empty in the middle.
                            transitionSpec = {
                                fadeIn(tween(PAGE_TRANSITION_MS)) togetherWith
                                    fadeOut(tween(PAGE_TRANSITION_MS, easing = HoldUntilEnd))
                            },
                            label = "first run",
                        ) { done ->
                            if (done) {
                                ZeroTermuxApp(snapshot, ssh, appearance, navigation, sync, dark, isDebugBuild, model)
                            } else {
                                Onboarding(appearance, dark, onAppearance = model::setAppearance, onFinish = model::finishOnboarding)
                            }
                        }
                    }
                }
            }
        }
    }
}
