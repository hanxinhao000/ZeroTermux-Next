package dev.zerotermux.common

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.WindowInsets

/** One action of a [BatchActionBar]; [destructive] actions take the error color. */
internal class BatchBarAction(
    val icon: Int,
    val label: String,
    val enabled: Boolean,
    val onClick: () -> Unit,
    val destructive: Boolean = false,
    /** Turns the icon to face the other way, for an arrow that points at a destination. */
    val mirrored: Boolean = false,
)

/**
 * The selection bar that takes the tab bar's place, or sits at the foot of a page in selection.
 * It keeps the tab bar's height whatever the language and font size, so a list scrolled to its
 * end does not move when the two swap: the actions share the width equally, and when a label no
 * longer fits beside its icon every action puts its icon above its label, as the tab bar does.
 */
@Composable
internal fun BatchActionBar(actions: List<BatchBarAction>) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.labelLarge
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    Surface(color = colors.surfaceContainer) {
        BoxWithConstraints(
            Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.appBottomBar)
                .height(BOTTOM_BAR_HEIGHT).padding(horizontal = 8.dp, vertical = 4.dp),
        ) {
            val slot = maxWidth / actions.size
            // Beside its icon a label has the slot less the icon, the gap and the button's padding.
            val inlineSpace = with(density) { (slot - 24.dp - 6.dp - 16.dp).roundToPx() }
            val inline = actions.all {
                measurer.measure(it.label, style.copy(fontWeight = FontWeight.Medium), softWrap = false).size.width <= inlineSpace
            }
            Row(Modifier.fillMaxWidth().fillMaxHeight()) {
                actions.forEach { action ->
                    ActionTextButton(
                        onClick = action.onClick,
                        enabled = action.enabled,
                        contentColor = if (action.destructive) colors.error else colors.primary,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                    ) {
                        if (inline) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                ActionIcon(action)
                                Text(action.label, style = style, maxLines = 1)
                            }
                        } else {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                ActionIcon(action)
                                Text(
                                    action.label,
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** The action's icon; a mirrored one turns over in place, so a change of direction is seen. */
@Composable
private fun ActionIcon(action: BatchBarAction) {
    val turn by animateFloatAsState(if (action.mirrored) -1f else 1f, tween(SHORT_UI_TRANSITION_MS * 2), label = "icon turn")
    AppIcon(action.icon, modifier = Modifier.size(INLINE_ICON_SIZE).graphicsLayer { scaleX = turn })
}
