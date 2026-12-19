package dev.zerotermux.terminal

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import androidx.compose.material3.Text
import dev.zerotermux.plugins.ui.resolve
import dev.zerotermux.common.appSystemBars

/** What the keyboard dock needs from the page to hold its content and carry the extra keys. */
internal class TerminalDock(
    /** The keyboard height the content keeps: held while the keyboard slides up, dropped first when it hides. */
    val heldImeBottomPx: Int,
    /** False while a hardware keyboard replaces the extra keys. */
    val keysShown: Boolean,
    /** The extra keys' height; zero while they are not shown. */
    val keysHeight: Dp,
    val keysBackground: Color,
    /**
     * The session the page shows; a tab set remembers its tab per session. Empty for a page
     * that shows no session.
     */
    val sessionKey: String = "",
    /**
     * Whether the top bar paints behind the status bar, as in the default terminal. A plugin
     * layout keeps the status bar clear itself, wherever it puts the bar, so a folded bar
     * leaves no strip behind.
     */
    val topBarUnderStatusBar: Boolean = true,
)

/** Tracks folds in progress, so the terminal resizes once when a fold settles instead of on every frame. */
@Stable
internal class TerminalLayoutMotion {
    private var folding by mutableIntStateOf(0)

    val settling: Boolean get() = folding > 0

    suspend fun fold(fraction: Animatable<Float, AnimationVector1D>, target: Float) {
        folding++
        try {
            fraction.animateTo(target, tween(SHORT_UI_TRANSITION_MS * 2))
        } finally {
            folding--
        }
    }
}

/**
 * Draws [layout]: the containers here, each leaf through [leaf] with the modifier its place in
 * the tree gives it and the modifier that folds it (see [foldModifier]); a leaf puts the fold on
 * its outermost element unless it has a reason to fold only part of itself, as the top bar does.
 * The page passes the terminal leaf as movable content, so the session views keep their
 * instances when a layout change moves the terminal node.
 */
@Composable
internal fun TerminalLayout(
    layout: TerminalLayoutNode,
    dock: TerminalDock,
    motion: TerminalLayoutMotion,
    modifier: Modifier = Modifier,
    leaf: @Composable (TerminalLayoutNode.Leaf, Modifier, Modifier) -> Unit,
) {
    LayoutNode(layout, vertical = true, modifier, dock, motion, leaf)
}

@Composable
private fun LayoutNode(
    node: TerminalLayoutNode,
    vertical: Boolean,
    modifier: Modifier,
    dock: TerminalDock,
    motion: TerminalLayoutMotion,
    leaf: @Composable (TerminalLayoutNode.Leaf, Modifier, Modifier) -> Unit,
) {
    val fold = foldModifier(node, vertical, motion, dock.topBarUnderStatusBar)
    val placed = modifier.then(fold)
    when (node) {
        is TerminalLayoutNode.Column -> Column(placed) {
            node.children.forEach { child ->
                val share = child.share
                LayoutNode(child, vertical = true, if (share != null) Modifier.weight(share).fillMaxWidth() else Modifier, dock, motion, leaf)
            }
        }
        is TerminalLayoutNode.Row -> Row(placed) {
            node.children.forEach { child ->
                val share = child.share
                LayoutNode(child, vertical = false, if (share != null) Modifier.weight(share).fillMaxHeight() else Modifier, dock, motion, leaf)
            }
        }
        is TerminalLayoutNode.Tabs -> LayoutTabs(node, placed, dock, motion, leaf)
        is TerminalLayoutNode.KeyboardDock -> KeyboardDock(node, placed, dock, motion, leaf)
        is TerminalLayoutNode.Leaf -> leaf(node, modifier, fold)
    }
}

/** A node's share along its container's axis: its own weight, else 1 when it fills. */
private val TerminalLayoutNode.share: Float?
    get() = weight ?: if (fills) 1f else null

/**
 * A plugin layout's tab set: the strip names the tabs and marks the chosen one for the screen
 * reader; the chosen tab's content fades in. Each session remembers its own tab.
 */
@Composable
private fun LayoutTabs(
    node: TerminalLayoutNode.Tabs,
    modifier: Modifier,
    dock: TerminalDock,
    motion: TerminalLayoutMotion,
    leaf: @Composable (TerminalLayoutNode.Leaf, Modifier, Modifier) -> Unit,
) {
    var chosen by rememberSaveable(dock.sessionKey, node.id) { mutableIntStateOf(0) }
    val shown = chosen.coerceIn(0, node.tabs.lastIndex)
    // The strip is drawn in the app's colors, like the bars around the terminal.
    Column(modifier.background(MaterialTheme.colorScheme.surface)) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            node.tabs.forEachIndexed { index, tab ->
                FilterChip(
                    selected = index == shown,
                    onClick = { chosen = index },
                    label = { Text(tab.label.resolve()) },
                    modifier = Modifier.semantics { role = Role.Tab },
                )
            }
        }
        Crossfade(
            targetState = shown,
            animationSpec = tween(SHORT_UI_TRANSITION_MS),
            modifier = Modifier.weight(1f).fillMaxWidth(),
            label = "terminal layout tab",
        ) { index ->
            LayoutNode(node.tabs[index].node, vertical = true, Modifier.fillMaxSize(), dock, motion, leaf)
        }
    }
}

/**
 * The content and the floating extra keys share the dock so the keys can follow the keyboard
 * frame by frame in placement without relayouting the terminal.
 */
@Composable
private fun KeyboardDock(
    node: TerminalLayoutNode.KeyboardDock,
    modifier: Modifier,
    dock: TerminalDock,
    motion: TerminalLayoutMotion,
    leaf: @Composable (TerminalLayoutNode.Leaf, Modifier, Modifier) -> Unit,
) {
    val density = LocalDensity.current
    val imeInsets = WindowInsets.ime
    val navInsets = WindowInsets.appSystemBars
    val keys = node.keys
    val contentBottom = with(density) {
        maxOf(dock.heldImeBottomPx, navInsets.getBottom(density)).toDp()
    } + if (keys != null) dock.keysHeight else Dp(0f)
    Box(modifier) {
        LayoutNode(node.content, vertical = true, Modifier.fillMaxSize().padding(bottom = contentBottom), dock, motion, leaf)
        if (keys != null) {
            // The strip under the keys, behind the navigation bar, takes the keys' color.
            if (dock.keysShown) {
                Box(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .background(dock.keysBackground)
                        .windowInsetsBottomHeight(navInsets),
                )
            }
            LayoutNode(
                keys,
                vertical = true,
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .offset {
                        val shift = maxOf(imeInsets.getBottom(this), navInsets.getBottom(this))
                        IntOffset(0, -shift)
                    },
                dock,
                motion,
                leaf,
            )
        }
    }
}

/**
 * Folds a hidden node away along its container's axis while it slides and fades, and unfolds it
 * when it shows again. It stays composed throughout. A shown node at rest gets no modifier at all.
 * The top bar paints behind the status bar, so its fold keeps that strip: the bar puts the fold on
 * its row inside the bar's background, which then still covers the strip.
 */
@Composable
private fun foldModifier(
    node: TerminalLayoutNode,
    vertical: Boolean,
    motion: TerminalLayoutMotion,
    topBarUnderStatusBar: Boolean,
): Modifier {
    val target = if (node.visible) 1f else 0f
    val fraction = remember { Animatable(target) }
    LaunchedEffect(target) {
        if (fraction.value != target) motion.fold(fraction, target)
    }
    if (target == 1f && !fraction.isRunning && fraction.value == 1f) return Modifier
    val reservedTop = if (node is TerminalLayoutNode.TopBar && topBarUnderStatusBar) WindowInsets.statusBars.getTop(LocalDensity.current) else 0
    return Modifier.clipToBounds().layout { measurable, constraints ->
        val placeable = measurable.measure(constraints)
        val shown = fraction.value
        if (vertical) {
            val height = (reservedTop + ((placeable.height - reservedTop) * shown).toInt().coerceAtLeast(0))
                .coerceAtMost(placeable.height)
                .coerceIn(constraints.minHeight, constraints.maxHeight)
            layout(placeable.width, height) {
                placeable.placeWithLayer(0, height - placeable.height) { alpha = shown }
            }
        } else {
            val width = (placeable.width * shown).toInt().coerceIn(constraints.minWidth, constraints.maxWidth)
            layout(width, placeable.height) {
                placeable.placeWithLayer(width - placeable.width, 0) { alpha = shown }
            }
        }
    }
}
