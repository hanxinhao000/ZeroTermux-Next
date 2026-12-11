package dev.zerotermux.common

import androidx.compose.runtime.getValue
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.translate

@Composable
internal fun ActionIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentColor: Color = LocalContentColor.current,
    content: @Composable () -> Unit,
) {
    val interactions = remember { MutableInteractionSource() }
    IconButton(
        onClick = onClick,
        modifier = modifier.size(48.dp).clip(CircleShape),
        enabled = enabled,
        interactionSource = interactions,
        colors = IconButtonDefaults.iconButtonColors(
            containerColor = pressColor(interactions),
            contentColor = contentColor,
        ),
        content = content,
    )
}

@Composable
internal fun ActionTextButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentPadding: PaddingValues = ButtonDefaults.TextButtonContentPadding,
    contentColor: Color = MaterialTheme.colorScheme.primary,
    containerColor: Color = Color.Transparent,
    content: @Composable RowScope.() -> Unit,
) {
    val interactions = remember { MutableInteractionSource() }
    TextButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        shape = CircleShape,
        interactionSource = interactions,
        colors = ButtonDefaults.textButtonColors(
            containerColor = pressColor(interactions, containerColor),
            contentColor = contentColor,
        ),
        contentPadding = contentPadding,
        content = content,
    )
}

/*
 * Rows, switches, checkboxes and selectable items share one highlight: a rounded rectangle a little
 * inside the item, shown while it is pressed or holds keyboard focus. The platform ripple filled
 * the item's whole rectangle, so on full-width rows the feedback had square corners; it is no
 * longer drawn. Items already inside a rounded container pass an inset of zero and let the
 * container's shape clip it.
 */

/** Corner of the press highlight on rows and other items. */
internal val PressShape: Shape = RoundedCornerShape(12.dp)

/** How far the highlight sits inside a full-width row, so its corners show. */
internal val PressInset = PaddingValues(horizontal = 8.dp, vertical = 2.dp)

@Composable
internal fun Modifier.actionRow(
    onClickLabel: String? = null,
    onLongClickLabel: String? = null,
    onLongClick: (() -> Unit)? = null,
    shape: Shape = PressShape,
    inset: PaddingValues = PressInset,
    onClick: () -> Unit,
): Modifier {
    val interactions = remember { MutableInteractionSource() }
    val modifier = pressHighlight(interactions, shape, inset)
    return if (onLongClick == null) {
        modifier.clickable(
            interactionSource = interactions, indication = null,
            onClickLabel = onClickLabel, onClick = onClick,
        )
    } else {
        modifier.combinedClickable(
            interactionSource = interactions, indication = null,
            onClickLabel = onClickLabel, onLongClickLabel = onLongClickLabel,
            onLongClick = onLongClick, hapticFeedbackEnabled = true, onClick = onClick,
        )
    }
}

@Composable
internal fun Modifier.actionCheckbox(checked: Boolean, onToggle: () -> Unit): Modifier {
    val interactions = remember { MutableInteractionSource() }
    return pressHighlight(interactions, PressShape, PressInset).toggleable(
        value = checked, interactionSource = interactions, indication = null,
        role = Role.Checkbox, onValueChange = { onToggle() },
    )
}

@Composable
internal fun Modifier.actionSwitch(checked: Boolean, enabled: Boolean = true, onValueChange: (Boolean) -> Unit): Modifier {
    val interactions = remember { MutableInteractionSource() }
    return pressHighlight(interactions, PressShape, PressInset).toggleable(
        value = checked, interactionSource = interactions, indication = null,
        enabled = enabled, role = Role.Switch, onValueChange = onValueChange,
    )
}

@Composable
internal fun Modifier.actionSelection(
    selected: Boolean,
    role: Role,
    enabled: Boolean = true,
    shape: Shape = PressShape,
    inset: PaddingValues = PressInset,
    onClick: () -> Unit,
): Modifier {
    val interactions = remember { MutableInteractionSource() }
    return pressHighlight(interactions, shape, inset).selectable(
        selected = selected,
        interactionSource = interactions,
        indication = null,
        enabled = enabled,
        role = role,
        onClick = onClick,
    )
}

@Composable
private fun Modifier.pressHighlight(
    interactions: MutableInteractionSource,
    shape: Shape,
    inset: PaddingValues,
): Modifier {
    val color = pressColor(interactions)
    // Drawn over the content as a translucent layer: rows such as ListItem paint an opaque
    // container of their own, which hid a highlight drawn behind it.
    return drawWithContent {
        drawContent()
        if (color.alpha == 0f) return@drawWithContent
        val left = inset.calculateLeftPadding(layoutDirection).toPx()
        val top = inset.calculateTopPadding().toPx()
        val area = Size(
            size.width - left - inset.calculateRightPadding(layoutDirection).toPx(),
            size.height - top - inset.calculateBottomPadding().toPx(),
        )
        if (area.width <= 0f || area.height <= 0f) return@drawWithContent
        translate(left, top) { drawOutline(shape.createOutline(area, layoutDirection, this), color) }
    }
}

/**
 * The pressed highlight. A tap lasts a few tens of milliseconds and usually opens the next page
 * on release, so a highlight that lived only while the finger was down was gone before it could
 * be seen: it now stays at least [PRESS_HOLD_MS] and then fades over [PRESS_RELEASE_MS], both
 * scaled with the animation length setting. The action itself is never delayed.
 */
@Composable
private fun pressColor(interactions: MutableInteractionSource, base: Color = Color.Transparent): Color {
    val pressed by interactions.collectIsPressedAsState()
    val focused by interactions.collectIsFocusedAsState()
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(pressed) {
        if (pressed) {
            shown = true
        } else if (shown) {
            delay(PRESS_HOLD_MS.toLong())
            shown = false
        }
    }
    val target = if (shown || focused) MaterialTheme.colorScheme.onSurface.copy(alpha = PRESS_ALPHA).compositeOver(base)
    else base
    return animateColorAsState(target, animationSpec = tween(if (shown || focused) 0 else PRESS_RELEASE_MS)).value
}

private const val PRESS_ALPHA = 0.10f
private val PRESS_HOLD_MS: Int get() = MotionScale.ms(120)
private val PRESS_RELEASE_MS: Int get() = MotionScale.ms(200)
