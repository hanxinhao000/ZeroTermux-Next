package io.zerotermux.next.settings

import io.zerotermux.next.app.Destination
import io.zerotermux.next.common.ThemeColor
import io.zerotermux.next.common.ThemeMode

internal data class AppearanceSettings(val mode: ThemeMode, val color: ThemeColor)

internal data class HomeDisplaySettings(
    val showLocal: Boolean,
    val showSsh: Boolean,
    val sshFirst: Boolean,
)

internal data class NavigationSettings(val startPage: Destination, val home: HomeDisplaySettings)
