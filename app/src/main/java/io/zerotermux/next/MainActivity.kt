package io.zerotermux.next

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.getValue
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.zerotermux.next.app.PrototypeViewModel
import io.zerotermux.next.app.ShortcutAction
import io.zerotermux.next.app.ZeroTermuxApp
import io.zerotermux.next.common.ThemeMode
import io.zerotermux.next.common.ZeroTermuxTheme
import io.zerotermux.next.settings.data.AppLanguages
import io.zerotermux.next.settings.ui.LanguageTransition
import io.zerotermux.next.ssh.ui.LocalSshKeys

class MainActivity : ComponentActivity() {
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        ShortcutAction.from(intent)?.let {
            ViewModelProvider(this)[PrototypeViewModel::class.java].shortcutRequest.value = it
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLanguages.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val model = ViewModelProvider(this)[PrototypeViewModel::class.java]
        if (savedInstanceState == null) model.shortcutRequest.value = ShortcutAction.from(intent)
        val isDebugBuild = BuildConfig.SAMPLE_TOOLS
        setContent {
            val snapshot by model.backend.snapshot.collectAsStateWithLifecycle()
            val appearance by model.appearance.collectAsStateWithLifecycle()
            val ssh by model.ssh.snapshot.collectAsStateWithLifecycle()
            val navigation by model.navigation.collectAsStateWithLifecycle()
            val sync by model.sync.configuration.collectAsStateWithLifecycle()
            val dark = when (appearance.mode) {
                ThemeMode.System -> isSystemInDarkTheme()
                ThemeMode.Light -> false
                ThemeMode.Dark -> true
            }
            SideEffect {
                val transparent = android.graphics.Color.TRANSPARENT
                val barStyle = if (dark) {
                    SystemBarStyle.dark(transparent)
                } else {
                    SystemBarStyle.light(transparent, android.graphics.Color.BLACK)
                }
                enableEdgeToEdge(statusBarStyle = barStyle, navigationBarStyle = barStyle)
            }
            ZeroTermuxTheme(appearance.color, dark) {
                LanguageTransition {
                    CompositionLocalProvider(LocalSshKeys provides model.sshKeys) {
                        ZeroTermuxApp(snapshot, ssh, appearance, navigation, sync, dark, isDebugBuild, model)
                    }
                }
            }
        }
    }
}
