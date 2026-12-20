package dev.zerotermux.terminal

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import dev.zerotermux.common.LocalSystemBarsDark
import dev.zerotermux.common.ThemeColor
import dev.zerotermux.common.ZeroTermuxTheme

/**
 * The terminal page's bars. Following the app, they keep the app's mode; set to dark, the page
 * takes the app's dark theme in the same theme color, so a light app does not put a light bar
 * over a dark terminal, and the status bar icons turn light with it. A Termux environment whose
 * `night-mode` is `true` or `false` ([forcedDark]) sets the page's mode itself, either way.
 */
@Composable
internal fun TerminalPageTheme(
    barDark: Boolean,
    color: ThemeColor,
    forcedDark: Boolean? = null,
    content: @Composable () -> Unit,
) {
    val dark = forcedDark ?: barDark
    if (forcedDark == null && !barDark) {
        content()
        return
    }
    val systemBars = LocalSystemBarsDark.current
    DisposableEffect(systemBars, dark) {
        systemBars.value = dark
        onDispose { systemBars.value = null }
    }
    ZeroTermuxTheme(color, dark = dark, content = content)
}
