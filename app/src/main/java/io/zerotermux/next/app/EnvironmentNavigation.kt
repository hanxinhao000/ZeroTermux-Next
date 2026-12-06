package io.zerotermux.next.app

import androidx.compose.runtime.getValue
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBarDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.zerotermux.next.R
import io.zerotermux.next.common.SHORT_UI_TRANSITION_MS
import io.zerotermux.next.common.actionSelection
import io.zerotermux.next.common.stringResource

internal enum class Destination(val label: Int, val icon: Int) {
    Environments(R.string.environments, R.drawable.ic_layers),
    Sessions(R.string.sessions, R.drawable.ic_terminal),
    Plugins(R.string.plugins, R.drawable.ic_plugins),
}

@Composable
internal fun EnvironmentNavigation(selected: Destination, onSelect: (Destination) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.labelMedium
    val widestStyle = style.copy(fontWeight = FontWeight.SemiBold)
    val labels = Destination.entries.map { stringResource(it.label) }
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current

    Surface(color = colors.surfaceContainer) {
        BoxWithConstraints(
            Modifier.fillMaxWidth().windowInsetsPadding(NavigationBarDefaults.windowInsets),
        ) {
            val tabWidth = maxWidth / Destination.entries.size
            val labelWidths = labels.map { measurer.measure(it, widestStyle, softWrap = false).size.width }
            val inlineSpace = with(density) { (tabWidth - 48.dp).roundToPx() }
            val stackedSpace = with(density) { (tabWidth - 16.dp).roundToPx() }
            val inline = labelWidths.all { it <= inlineSpace }
            // Each tab fades its own surface in or out instead of one shape sliding across the bar,
            // so the selected tab always stays joined to the page above it.
            val fractions = Destination.entries.map { item ->
                animateFloatAsState(
                    targetValue = if (item == selected) 1f else 0f,
                    animationSpec = tween(SHORT_UI_TRANSITION_MS),
                    label = "navigation tab ${item.name}",
                ).value
            }
            Canvas(Modifier.matchParentSize()) {
                val width = tabWidth.toPx()
                val bottom = size.height - TabBottomGap.toPx()
                val join = 10.dp.toPx()
                val corner = TabCorner.toPx()
                fractions.forEachIndexed { index, fraction ->
                    if (fraction <= 0f) return@forEachIndexed
                    val start = if (layoutDirection == LayoutDirection.Ltr) width * index
                    else size.width - width * (index + 1)
                    val end = start + width
                    val tab = Path().apply {
                        moveTo(start - join, 0f)
                        quadraticTo(start, 0f, start, join)
                        lineTo(start, bottom - corner)
                        quadraticTo(start, bottom, start + corner, bottom)
                        lineTo(end - corner, bottom)
                        quadraticTo(end, bottom, end, bottom - corner)
                        lineTo(end, join)
                        quadraticTo(end, 0f, end + join, 0f)
                        close()
                    }
                    drawPath(tab, colors.background, alpha = fraction)
                    val markWidth = 18.dp.toPx() * (0.4f + 0.6f * fraction)
                    drawRoundRect(
                        color = colors.primary,
                        alpha = fraction,
                        topLeft = Offset(start + width / 2 - markWidth / 2, bottom - 7.dp.toPx()),
                        size = Size(markWidth, 3.dp.toPx()),
                        cornerRadius = CornerRadius(1.5.dp.toPx()),
                    )
                }
            }
            Row(Modifier.fillMaxWidth().selectableGroup()) {
                Destination.entries.forEach { item ->
                    val isSelected = item == selected
                    val label = labels[item.ordinal]
                    val shortLabel = if (labelWidths[item.ordinal] <= stackedSpace) label
                    else when (item) {
                        Destination.Environments -> stringResource(R.string.environments_compact)
                        Destination.Sessions -> stringResource(R.string.sessions_compact)
                        Destination.Plugins -> label
                    }
                    val tint = if (isSelected) colors.primary else colors.onSurfaceVariant
                    // Press feedback takes the same rounded shape as the selected tab, not a square tile.
                    Box(
                        modifier = Modifier.weight(1f)
                            .heightIn(min = 72.dp)
                            .padding(bottom = TabBottomGap)
                            .clip(RoundedCornerShape(bottomStart = TabCorner, bottomEnd = TabCorner))
                            .actionSelection(selected = isSelected, role = Role.Tab, onClick = { onSelect(item) })
                            .padding(horizontal = 8.dp, vertical = 8.dp)
                            .padding(bottom = 4.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        val icon: @Composable () -> Unit = {
                            Icon(painterResource(item.icon), contentDescription = null, tint = tint)
                        }
                        val text: @Composable () -> Unit = {
                            if (shortLabel != label) {
                                Text(
                                    text = shortLabel,
                                    color = tint,
                                    style = if (isSelected) widestStyle else style,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.clearAndSetSemantics { contentDescription = label },
                                )
                            } else {
                                Text(
                                    text = label,
                                    color = tint,
                                    style = if (isSelected) widestStyle else style,
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                        if (inline) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                icon()
                                text()
                            }
                        } else {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                icon()
                                text()
                            }
                        }
                    }
                }
            }
        }
    }
}

private val TabBottomGap = 4.dp
private val TabCorner = 18.dp
