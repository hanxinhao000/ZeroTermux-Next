package dev.zerotermux.common

import androidx.compose.runtime.getValue
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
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

@Composable
internal fun Modifier.actionRow(
    onClickLabel: String? = null,
    onLongClickLabel: String? = null,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
): Modifier {
    val interactions = remember { MutableInteractionSource() }
    val modifier = background(pressColor(interactions))
    return if (onLongClick == null) {
        modifier.clickable(
            interactionSource = interactions, indication = LocalIndication.current,
            onClickLabel = onClickLabel, onClick = onClick,
        )
    } else {
        modifier.combinedClickable(
            interactionSource = interactions, indication = LocalIndication.current,
            onClickLabel = onClickLabel, onLongClickLabel = onLongClickLabel,
            onLongClick = onLongClick, hapticFeedbackEnabled = true, onClick = onClick,
        )
    }
}

@Composable
internal fun Modifier.actionCheckbox(checked: Boolean, onToggle: () -> Unit): Modifier {
    val interactions = remember { MutableInteractionSource() }
    return background(pressColor(interactions)).toggleable(
        value = checked, interactionSource = interactions, indication = LocalIndication.current,
        role = Role.Checkbox, onValueChange = { onToggle() },
    )
}

@Composable
internal fun Modifier.actionSwitch(checked: Boolean, enabled: Boolean = true, onValueChange: (Boolean) -> Unit): Modifier {
    val interactions = remember { MutableInteractionSource() }
    return background(pressColor(interactions)).toggleable(
        value = checked, interactionSource = interactions, indication = LocalIndication.current,
        enabled = enabled, role = Role.Switch, onValueChange = onValueChange,
    )
}

@Composable
internal fun Modifier.actionSelection(selected: Boolean, role: Role, enabled: Boolean = true, onClick: () -> Unit): Modifier {
    val interactions = remember { MutableInteractionSource() }
    return background(pressColor(interactions)).selectable(
        selected = selected,
        interactionSource = interactions,
        indication = LocalIndication.current,
        enabled = enabled,
        role = role,
        onClick = onClick,
    )
}

@Composable
private fun pressColor(interactions: MutableInteractionSource, base: Color = Color.Transparent): Color {
    val pressed by interactions.collectIsPressedAsState()
    val target = if (pressed) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f).compositeOver(base)
    else base
    return animateColorAsState(target, animationSpec = tween(if (pressed) 0 else 110)).value
}
