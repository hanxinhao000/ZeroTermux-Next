package dev.zerotermux.common

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.tappableElement
import androidx.compose.foundation.layout.union
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable

/*
 * A large-screen taskbar (Samsung DeX, and tablets that keep the taskbar shown under gesture
 * navigation) is reported as a tappable element, not as part of the navigation bar: padding
 * content for the navigation bar alone leaves the last rows of a page under the taskbar. Every
 * place that keeps content clear of the system bars uses these instead, so the taskbar is avoided
 * everywhere at once. On phones the tappable element is the button navigation bar or nothing,
 * which the system bars already cover, so nothing changes there.
 */

/** The system bars plus tappable system UI such as a taskbar. */
internal val WindowInsets.Companion.appSystemBars: WindowInsets
    @Composable
    @NonRestartableComposable
    get() = systemBars.union(tappableElement)

/** What a bottom navigation bar or bottom action bar keeps clear of: the sides and the bottom. */
internal val WindowInsets.Companion.appBottomBar: WindowInsets
    @Composable
    @NonRestartableComposable
    get() = appSystemBars.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)

/** Safe drawing area for full-screen pages that draw their own background. */
internal val WindowInsets.Companion.appSafeDrawing: WindowInsets
    @Composable
    @NonRestartableComposable
    get() = safeDrawing.union(tappableElement)

/** A bottom sheet's content insets, kept clear of a taskbar as well. */
@OptIn(ExperimentalMaterial3Api::class)
internal val appBottomSheetInsets: @Composable () -> WindowInsets = {
    BottomSheetDefaults.windowInsets.union(WindowInsets.tappableElement.only(WindowInsetsSides.Bottom))
}
