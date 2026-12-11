package dev.zerotermux.app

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
import dev.zerotermux.R
import dev.zerotermux.common.BOTTOM_BAR_HEIGHT
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import dev.zerotermux.common.actionSelection
import dev.zerotermux.common.stringResource
import dev.zerotermux.settings.Destination
import androidx.compose.ui.geometry.Rect
import androidx.compose.foundation.layout.PaddingValues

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
                val join = TabJoin.toPx()
                val corner = TabCorner.toPx()
                fractions.forEachIndexed { index, fraction ->
                    if (fraction <= 0f) return@forEachIndexed
                    val start = if (layoutDirection == LayoutDirection.Ltr) width * index
                    else size.width - width * (index + 1)
                    val end = start + width
                    val tab = Path().apply {
                        // Circular arcs, the same corners the press highlight below gets from
                        // RoundedCornerShape; quadratic curves were flatter and the two outlines
                        // did not line up.
                        moveTo(start - join, 0f)
                        arcTo(Rect(start - 2 * join, 0f, start, 2 * join), 270f, 90f, false)
                        lineTo(start, bottom - corner)
                        arcTo(Rect(start, bottom - 2 * corner, start + 2 * corner, bottom), 180f, -90f, false)
                        lineTo(end - corner, bottom)
                        arcTo(Rect(end - 2 * corner, bottom - 2 * corner, end, bottom), 90f, -90f, false)
                        lineTo(end, join)
                        arcTo(Rect(end, 0f, end + 2 * join, 2 * join), 180f, 90f, false)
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
                    // The press highlight's top corners have the radius of the selected tab's curve
                    // into its neighbour, so beside the selected tab the two outlines coincide and
                    // the translucent highlight never overlaps that curve; its bottom corners are
                    // the selected tab's own.
                    Box(
                        modifier = Modifier.weight(1f)
                            .heightIn(min = BOTTOM_BAR_HEIGHT)
                            .padding(bottom = TabBottomGap)
                            .actionSelection(
                                selected = isSelected,
                                role = Role.Tab,
                                shape = RoundedCornerShape(TabJoin, TabJoin, TabCorner, TabCorner),
                                inset = PaddingValues(0.dp),
                                onClick = { onSelect(item) },
                            )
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

/** Radius of the selected tab's curve where it joins the page above, into the neighbouring tabs. */
private val TabJoin = 10.dp
