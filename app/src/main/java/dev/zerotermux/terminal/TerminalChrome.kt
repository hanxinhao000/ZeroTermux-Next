package dev.zerotermux.terminal

import android.content.Context
import android.view.accessibility.AccessibilityManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS

/** The one-time tips about hiding the top bar; the names are what [dev.zerotermux.terminal.data.TerminalTips] stores. */
internal const val TIP_HIDE_BAR = "hide_bar"
internal const val TIP_SHOW_BAR = "show_bar"

/** How long a tip stays up when nobody touches the terminal. */
internal const val TIP_VISIBLE_MS = 4000L

/**
 * Collapses the content below to [fraction] of its height, sliding it up while it fades. The
 * first [reserved] pixels stay: the top bar keeps the strip behind the status bar, which the
 * bar's own background still has to cover when its row is gone.
 */
@Composable
internal fun Modifier.chromeReveal(fraction: Float, reserved: WindowInsets? = null): Modifier {
    val reservedTop = reserved?.getTop(LocalDensity.current) ?: 0
    return this.clipToBounds().layout { measurable, constraints ->
        val placeable = measurable.measure(constraints)
        val shown = reservedTop + ((placeable.height - reservedTop) * fraction).toInt().coerceAtLeast(0)
        val height = shown.coerceAtMost(placeable.height)
        layout(placeable.width, height) {
            placeable.placeWithLayer(0, height - placeable.height) { alpha = fraction }
        }
    }
}

/** Whether a screen reader is exploring by touch, where a double tap is its own activate gesture. */
@Composable
internal fun rememberTouchExploration(): State<Boolean> {
    val context = LocalContext.current
    val manager = remember(context) { context.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager }
    val state = remember(manager) { mutableStateOf(manager.isTouchExplorationEnabled) }
    DisposableEffect(manager) {
        val listener = AccessibilityManager.TouchExplorationStateChangeListener { state.value = it }
        manager.addTouchExplorationStateChangeListener(listener)
        state.value = manager.isTouchExplorationEnabled
        onDispose { manager.removeTouchExplorationStateChangeListener(listener) }
    }
    return state
}

/** A pill over the terminal that says what a gesture does; it carries no button, a touch anywhere dismisses it. */
@Composable
internal fun TerminalTip(text: String?, modifier: Modifier = Modifier) {
    // The words stay through the fade-out, when the state above is already null.
    var shown by remember { mutableStateOf("") }
    if (text != null) shown = text
    AnimatedVisibility(
        visible = text != null,
        modifier = modifier,
        enter = fadeIn(tween(SHORT_UI_TRANSITION_MS)),
        exit = fadeOut(tween(SHORT_UI_TRANSITION_MS)),
        label = "terminal tip",
    ) {
        Surface(
            shape = RoundedCornerShape(50),
            color = MaterialTheme.colorScheme.inverseSurface,
            contentColor = MaterialTheme.colorScheme.inverseOnSurface,
        ) {
            Text(
                shown,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}
