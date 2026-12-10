package dev.zerotermux.settings

import dev.zerotermux.R
import dev.zerotermux.common.ThemeColor
import dev.zerotermux.common.ThemeMode

internal data class AppearanceSettings(val mode: ThemeMode, val color: ThemeColor)

/** Terminal font sizes in sp the Appearance page and the pinch gesture can set. */
internal val TERMINAL_FONT_SIZES = 8..28
internal const val DEFAULT_TERMINAL_FONT_SIZE = 13

internal data class HomeDisplaySettings(
    val showLocal: Boolean,
    val showSsh: Boolean,
    val sshFirst: Boolean,
)

/** The three top-level destinations of the bottom bar. */
internal enum class Destination(val label: Int, val icon: Int) {
    Environments(R.string.environments, R.drawable.ic_layers),
    Sessions(R.string.sessions, R.drawable.ic_terminal),
    Plugins(R.string.plugins, R.drawable.ic_plugins),
}

internal data class NavigationSettings(val startPage: Destination, val home: HomeDisplaySettings)
