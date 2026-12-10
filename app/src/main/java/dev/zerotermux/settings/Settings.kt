package dev.zerotermux.settings

import dev.zerotermux.R
import dev.zerotermux.common.ThemeColor
import dev.zerotermux.common.ThemeMode

internal data class AppearanceSettings(val mode: ThemeMode, val color: ThemeColor)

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
