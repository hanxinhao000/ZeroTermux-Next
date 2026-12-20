package dev.zerotermux

import dev.zerotermux.common.HoldUntilEnd
import dev.zerotermux.common.LocalSystemBarsDark
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.CompositionLocalProvider
import dev.zerotermux.common.PAGE_TRANSITION_MS
import dev.zerotermux.app.AccessServers
import dev.zerotermux.app.AppTermuxAm
import dev.zerotermux.app.Onboarding
import dev.zerotermux.app.PluginFileOpen
import dev.zerotermux.app.entryInvalidReasonRes
import androidx.compose.animation.togetherWith
import androidx.compose.animation.fadeOut
import androidx.compose.animation.fadeIn
import androidx.compose.animation.core.tween
import androidx.compose.animation.AnimatedContent
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import androidx.compose.runtime.getValue
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalConfiguration
import androidx.core.view.WindowCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zerotermux.app.AppForeground
import dev.zerotermux.app.PrototypeViewModel
import dev.zerotermux.app.ShortcutAction
import dev.zerotermux.app.ShortcutHandoff
import dev.zerotermux.app.ShortcutRequest
import dev.zerotermux.app.ZeroTermuxApp
import dev.zerotermux.common.CrashGuard
import dev.zerotermux.common.RepairMode
import dev.zerotermux.plugins.data.PluginEntryHome
import dev.zerotermux.plugins.data.PluginEntryRequests
import dev.zerotermux.plugins.data.PluginEntryShortcuts
import dev.zerotermux.plugins.entry.PluginEntryHandoff
import dev.zerotermux.common.ThemeMode
import dev.zerotermux.common.ZeroTermuxTheme
import dev.zerotermux.settings.data.AppLanguages
import dev.zerotermux.app.LanguageTransition
import dev.zerotermux.files.data.sharedFilesFrom

class MainActivity : ComponentActivity() {
    private var handlingBackKey = false
    private var wasPaused = false

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) handlingBackKey = false
    }

    // Activity.dispatchKeyEvent is public platform API, but androidx.core.app.ComponentActivity
    // annotates its override @RestrictTo(LIBRARY_GROUP_PREFIX).
    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // With predictive back disabled, system back arrives as synthesized KEYCODE_BACK events.
        // AndroidComposeView maps KEYCODE_BACK to FocusDirection.Exit while focusable children
        // (such as the terminal's ImeInputView and focusable wrappers) hold focus, consuming Back
        // presses before they reach onBackPressedDispatcher. IME hiding still runs earlier in
        // ViewRootImpl's ImeBackAnimationController / ImeInputStage.
        if (event.keyCode == KeyEvent.KEYCODE_BACK && onBackPressedDispatcher.hasEnabledCallbacks()) {
            when (event.action) {
                KeyEvent.ACTION_DOWN -> {
                    if (event.repeatCount == 0) handlingBackKey = true
                    return true
                }
                KeyEvent.ACTION_UP -> {
                    val trigger = handlingBackKey && !event.isCanceled
                    handlingBackKey = false
                    if (trigger) onBackPressedDispatcher.onBackPressed()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val model = ViewModelProvider(this)[PrototypeViewModel::class.java]
        // A repair launch on a warm start cannot rebuild the backends; the plugin
        // store toggles at runtime instead, driven by the app layer.
        consumeShortcut(intent)?.let { model.shortcutRequest.value = it }
        PluginFileOpen.from(intent)?.let { model.pluginOpenRequest.value = it }
        sharedFilesFrom(this, intent)?.let { model.shareRequest.value = it }
        consumePluginEntry(intent)
    }

    private fun consumeShortcut(intent: Intent): ShortcutRequest? {
        // Recents can redeliver an old launch. Only a new, authenticated handoff may change state.
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return null
        val request = ShortcutHandoff.consume(intent.getStringExtra(ShortcutHandoff.EXTRA_TOKEN))
            ?: return null
        RepairMode.followShortcut(request.action == ShortcutAction.Repair)
        return request
    }

    /** A pinned plugin entry arrives through the same single-use-token handoff as shortcuts. */
    private fun consumePluginEntry(intent: Intent) {
        PluginEntryHandoff.consume(intent.getStringExtra(PluginEntryHandoff.EXTRA_TOKEN))
            ?.let(PluginEntryRequests::offer)
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLanguages.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Startup is guarded from before the backends exist until the loaded plugins have
        // been drawn, the effect below; CrashGuard.beginStartup says where it ends.
        CrashGuard.beginStartup()
        // Must precede the view model: it builds the backends that read the flag.
        val request = consumeShortcut(intent)
        val model = ViewModelProvider(this)[PrototypeViewModel::class.java]
        model.pluginHostUi.attach(this)
        // An automatic repair session opens on the repair page through the same request the
        // launcher's repair shortcut makes. Taken once per process, so a rotation keeps the
        // page's own state; another shortcut has already ended the session.
        val automaticRepair = RepairMode.takeAutomaticOpening()
        (request ?: ShortcutRequest(ShortcutAction.Repair).takeIf { automaticRepair })
            ?.let { model.shortcutRequest.value = it }
        // A rotation recreates the activity with the same intent: the package to install or the
        // files shared with it were taken the first time, and may already have been handled.
        // Shortcuts and plugin entries hand over one-time tokens and need no such guard.
        if (savedInstanceState == null) {
            PluginFileOpen.from(intent)?.let { model.pluginOpenRequest.value = it }
            sharedFilesFrom(this, intent)?.let { model.shareRequest.value = it }
        }
        consumePluginEntry(intent)
        // The pinned-shortcut reconciler and the home-entry resolver collect process-wide
        // state; starting them here covers launches that never open those surfaces.
        // A pinned shortcut whose entry stopped resolving is disabled with the reason the
        // launcher shows when it is tapped.
        PluginEntryShortcuts.disableReasonText = { applicationContext.getString(entryInvalidReasonRes(it)) }
        PluginEntryShortcuts.ensureStarted(applicationContext)
        PluginEntryHome.ensureStarted(applicationContext)
        // The access servers (MCP endpoint, remote web access) must also come back after
        // the process died while one of them was enabled.
        AccessServers.ensureStarted(applicationContext)
        // Each Termux environment's am socket comes up with its first running session.
        AppTermuxAm.ensureStarted(applicationContext)
        val isDebugBuild = BuildConfig.DEBUG_TOOLS
        setContent {
            LaunchedEffect(Unit) {
                model.plugins.awaitLoaded()
                // The published plugins are composed in the next frame; once the frame
                // after it begins, that one has been laid out and drawn.
                withFrameNanos { }
                withFrameNanos { }
                CrashGuard.endStartup()
            }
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
            val configuration = LocalConfiguration.current
            // Re-apply after configuration changes: configChanges keeps the activity alive on
            // in-place locale switches while the system resets decor bar appearance to theme defaults.
            LaunchedEffect(barsDark, configuration) {
                val controller = WindowCompat.getInsetsController(window, window.decorView)
                controller.isAppearanceLightStatusBars = !barsDark
                controller.isAppearanceLightNavigationBars = !barsDark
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
                                Onboarding(
                                    appearance,
                                    dark,
                                    onAppearance = model::setAppearance,
                                    home = navigation.home,
                                    onHome = { model.setNavigation(navigation.copy(home = it)) },
                                    onFinish = model::finishOnboarding,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val model = ViewModelProvider(this)[PrototypeViewModel::class.java]
        model.pluginHostUi.foreground = true
        AppForeground.set(true)
        if (wasPaused) {
            wasPaused = false
            model.catalogRepository.refresh()
        }
    }

    override fun onPause() {
        wasPaused = true
        ViewModelProvider(this)[PrototypeViewModel::class.java].pluginHostUi.foreground = false
        AppForeground.set(false)
        super.onPause()
    }

    override fun onStop() {
        // Nothing is drawn behind a stopped activity, and a kill in the background is ordinary.
        CrashGuard.endStartup()
        super.onStop()
    }

    override fun onDestroy() {
        ViewModelProvider(this)[PrototypeViewModel::class.java].pluginHostUi.detach()
        super.onDestroy()
    }
}
