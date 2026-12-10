package dev.zerotermux.terminal

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import dev.zerotermux.common.LocalSystemBarsDark
import dev.zerotermux.common.ThemeColor
import dev.zerotermux.common.ZeroTermuxTheme

/**
 * The terminal page's bars. Following the app, they keep the app's mode; set to dark, the page
 * takes the app's dark theme in the same theme color, so a light app does not put a light bar
 * over a dark terminal, and the status bar icons turn light with it.
 */
@Composable
internal fun TerminalPageTheme(barDark: Boolean, color: ThemeColor, content: @Composable () -> Unit) {
    if (!barDark) {
        content()
        return
    }
    val systemBars = LocalSystemBarsDark.current
    DisposableEffect(systemBars) {
        systemBars.value = true
        onDispose { systemBars.value = null }
    }
    ZeroTermuxTheme(color, dark = true, content = content)
}
