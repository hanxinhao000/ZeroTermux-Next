package dev.zerotermux.app

import androidx.compose.runtime.getValue
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.AppIcon
import dev.zerotermux.common.INLINE_ICON_SIZE
import dev.zerotermux.common.BOTTOM_BAR_HEIGHT
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import dev.zerotermux.common.actionSelection
import dev.zerotermux.common.stringResource
import dev.zerotermux.settings.Destination
import androidx.compose.ui.geometry.Rect
import dev.zerotermux.common.appBottomBar
import dev.zerotermux.common.appSystemBars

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
            Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.appBottomBar),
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
                    val shortLabel = tabShortLabel(item, label, labelWidths[item.ordinal], stackedSpace)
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

@Composable
private fun tabShortLabel(item: Destination, label: String, labelWidth: Int, maxWidthPx: Int): String =
    if (labelWidth <= maxWidthPx) label
    else when (item) {
        Destination.Environments -> stringResource(R.string.environments_compact)
        Destination.Sessions -> stringResource(R.string.sessions_compact)
        Destination.Plugins -> label
    }

@Composable
private fun rememberRailWidth(): Dp {
    val widestStyle = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold)
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val compactLabels = listOf(
        stringResource(R.string.environments_compact),
        stringResource(R.string.sessions_compact),
        stringResource(Destination.Plugins.label),
    )
    val maxWidthPx = compactLabels.maxOf {
        measurer.measure(it, widestStyle, softWrap = false).size.width
    }
    return maxOf(88.dp, with(density) { maxWidthPx.toDp() } + 32.dp).coerceAtMost(120.dp)
}

@Composable
internal fun NavigationRailSlot(
    topPadding: Dp,
    content: @Composable () -> Unit,
) {
    val railWidth = rememberRailWidth()
    val railInsets = WindowInsets.appSystemBars
        .only(WindowInsetsSides.Start + WindowInsetsSides.Bottom)
        .union(WindowInsets.displayCutout.only(WindowInsetsSides.Start))
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxHeight(),
    ) {
        Box(
            Modifier.fillMaxHeight()
                .padding(top = topPadding)
                .windowInsetsPadding(railInsets)
                .width(railWidth),
        ) {
            content()
        }
    }
}

@Composable
internal fun EnvironmentNavigationRail(selected: Destination, onSelect: (Destination) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.labelMedium
    val widestStyle = style.copy(fontWeight = FontWeight.SemiBold)
    val labels = Destination.entries.map { stringResource(it.label) }
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val labelWidths = labels.map { measurer.measure(it, widestStyle, softWrap = false).size.width }
        val availableSpace = with(density) { (maxWidth - TabBottomGap - 16.dp).roundToPx() }
        val fractions = Destination.entries.map { item ->
            animateFloatAsState(
                targetValue = if (item == selected) 1f else 0f,
                animationSpec = tween(SHORT_UI_TRANSITION_MS),
                label = "navigation rail tab ${item.name}",
            ).value
        }
        Canvas(Modifier.matchParentSize()) {
            val tabHeight = size.height / Destination.entries.size
            val edgeGap = TabBottomGap.toPx()
            val join = TabJoin.toPx()
            val corner = TabCorner.toPx()
            val isLtr = layoutDirection == LayoutDirection.Ltr
            val left = if (isLtr) edgeGap else 0f
            val right = if (isLtr) size.width else size.width - edgeGap
            fractions.forEachIndexed { index, fraction ->
                if (fraction <= 0f) return@forEachIndexed
                val top = tabHeight * index
                val bottom = top + tabHeight
                val tab = Path().apply {
                    if (isLtr) {
                        moveTo(right, top - join)
                        arcTo(Rect(right - 2 * join, top - 2 * join, right, top), 0f, 90f, false)
                        lineTo(left + corner, top)
                        arcTo(Rect(left, top, left + 2 * corner, top + 2 * corner), 270f, -90f, false)
                        lineTo(left, bottom - corner)
                        arcTo(Rect(left, bottom - 2 * corner, left + 2 * corner, bottom), 180f, -90f, false)
                        lineTo(right - join, bottom)
                        arcTo(Rect(right - 2 * join, bottom, right, bottom + 2 * join), 270f, 90f, false)
                    } else {
                        moveTo(0f, top - join)
                        arcTo(Rect(0f, top - 2 * join, 2 * join, top), 180f, -90f, false)
                        lineTo(right - corner, top)
                        arcTo(Rect(right - 2 * corner, top, right, top + 2 * corner), 270f, 90f, false)
                        lineTo(right, bottom - corner)
                        arcTo(Rect(right - 2 * corner, bottom - 2 * corner, right, bottom), 0f, 90f, false)
                        lineTo(join, bottom)
                        arcTo(Rect(0f, bottom, 2 * join, bottom + 2 * join), 270f, -90f, false)
                    }
                    close()
                }
                drawPath(tab, colors.background, alpha = fraction)
                val markHeight = 18.dp.toPx() * (0.4f + 0.6f * fraction)
                val markX = if (isLtr) left + 4.dp.toPx() else right - 7.dp.toPx()
                drawRoundRect(
                    color = colors.primary,
                    alpha = fraction,
                    topLeft = Offset(markX, top + tabHeight / 2 - markHeight / 2),
                    size = Size(3.dp.toPx(), markHeight),
                    cornerRadius = CornerRadius(1.5.dp.toPx()),
                )
            }
        }
        Column(Modifier.fillMaxSize().selectableGroup()) {
            Destination.entries.forEach { item ->
                val isSelected = item == selected
                val label = labels[item.ordinal]
                val shortLabel = tabShortLabel(item, label, labelWidths[item.ordinal], availableSpace)
                val tint = if (isSelected) colors.primary else colors.onSurfaceVariant
                Box(
                    modifier = Modifier.weight(1f)
                        .fillMaxWidth()
                        .padding(start = TabBottomGap)
                        .actionSelection(
                            selected = isSelected,
                            role = Role.Tab,
                            shape = RoundedCornerShape(
                                topStart = TabCorner,
                                bottomStart = TabCorner,
                                topEnd = TabJoin,
                                bottomEnd = TabJoin,
                            ),
                            inset = PaddingValues(0.dp),
                            onClick = { onSelect(item) },
                        )
                        .padding(horizontal = 6.dp, vertical = 6.dp)
                        .padding(start = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(painterResource(item.icon), contentDescription = null, tint = tint)
                        if (shortLabel != label) {
                            Text(
                                text = shortLabel,
                                color = tint,
                                style = if (isSelected) widestStyle else style,
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                modifier = Modifier.clearAndSetSemantics { contentDescription = label },
                            )
                        } else {
                            Text(
                                text = label,
                                color = tint,
                                style = if (isSelected) widestStyle else style,
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
    }
}

private class RailBatchAction(
    val icon: Int,
    val label: String,
    val enabled: Boolean,
    val onClick: () -> Unit,
    val color: Color,
)

@Composable
internal fun EnvironmentBatchRail(
    canStart: Boolean,
    canStop: Boolean,
    canExport: Boolean,
    canClone: Boolean,
    canDelete: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onExport: () -> Unit,
    onClone: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val actions = listOf(
        RailBatchAction(R.drawable.ic_play, stringResource(R.string.start), canStart, onStart, colors.primary),
        RailBatchAction(R.drawable.ic_stop, stringResource(R.string.stop), canStop, onStop, colors.primary),
        RailBatchAction(R.drawable.ic_export, stringResource(R.string.action_export), canExport, onExport, colors.primary),
        RailBatchAction(R.drawable.ic_copy, stringResource(R.string.action_clone), canClone, onClone, colors.primary),
        RailBatchAction(R.drawable.ic_delete, stringResource(R.string.action_delete), canDelete, onDelete, colors.error),
    )
    BoxWithConstraints(
        modifier = Modifier.fillMaxSize().padding(horizontal = 4.dp, vertical = 4.dp),
    ) {
        // Center actions when they fit comfortably; align to top when scrolled so neither edge clips.
        val fits = maxHeight >= 270.dp
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(2.dp, if (fits) Alignment.CenterVertically else Alignment.Top),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            actions.forEach { action ->
                ActionTextButton(
                    onClick = action.onClick,
                    enabled = action.enabled,
                    contentColor = action.color,
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp),
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        AppIcon(action.icon)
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

@Composable
internal fun SessionBatchRail(canClose: Boolean, onClose: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 4.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        ActionTextButton(
            onClick = onClose,
            enabled = canClose,
            contentColor = MaterialTheme.colorScheme.error,
            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                AppIcon(R.drawable.ic_close, modifier = Modifier.size(INLINE_ICON_SIZE))
                Text(
                    stringResource(R.string.close),
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}
