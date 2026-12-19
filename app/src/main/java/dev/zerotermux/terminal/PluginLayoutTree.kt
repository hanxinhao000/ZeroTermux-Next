package dev.zerotermux.terminal

import dev.zerotermux.plugins.layout.LayoutContainer
import dev.zerotermux.plugins.layout.LayoutContainerKind
import dev.zerotermux.plugins.layout.LayoutElement
import dev.zerotermux.plugins.layout.LayoutLeaf
import dev.zerotermux.plugins.layout.LayoutNode
import dev.zerotermux.plugins.layout.LayoutTabs
import dev.zerotermux.plugins.layout.TerminalLayout as PluginLayout
import dev.zerotermux.plugins.layout.drawnWeight

/**
 * The page's tree for [pluginId]'s checked layout in the current orientation: the format's
 * nodes become the page's own, so the default terminal and a plugin's are drawn by the same
 * renderer. The terminal leaf brings the parts that belong to it (spec 6.1, 6.4): the session's
 * state bar and the AI's bar under it, which no layout can drop. A column whose last child is
 * `keys` with `followKeyboard` becomes the keyboard dock, and a layout without one sits in a
 * dock without keys, so nothing ends up under the soft keyboard.
 *
 * Throws [IllegalStateException] when the tree breaks what the check guarantees, which is a
 * fault in the app; the caller falls back to the default terminal.
 */
internal fun PluginLayout.toPageTree(pluginId: String, landscape: Boolean): TerminalLayoutNode {
    val tree = treeFor(landscape).toPageNode(pluginId)
    val terminals = tree.leaves().count { it is TerminalLayoutNode.TerminalView }
    check(terminals == 1) { "a checked layout drew $terminals terminals" }
    return if (tree.hasDock()) tree else TerminalLayoutNode.KeyboardDock(tree, keys = null)
}

private fun LayoutNode.toPageNode(pluginId: String): TerminalLayoutNode = when (this) {
    is LayoutContainer -> when (kind) {
        LayoutContainerKind.Row -> TerminalLayoutNode.Row(children.map { it.toPageNode(pluginId) }, weight = drawnWeight)
        LayoutContainerKind.Column -> {
            val last = children.lastOrNull() as? LayoutLeaf
            val follows = (last?.element as? LayoutElement.Keys)?.followKeyboard == true
            if (follows) {
                TerminalLayoutNode.KeyboardDock(
                    content = TerminalLayoutNode.Column(children.dropLast(1).map { it.toPageNode(pluginId) }),
                    keys = TerminalLayoutNode.ExtraKeys(),
                    // The dock fills what it is given, so it always takes a share.
                    weight = drawnWeight ?: 1f,
                )
            } else {
                TerminalLayoutNode.Column(children.map { it.toPageNode(pluginId) }, weight = drawnWeight)
            }
        }
    }
    is LayoutTabs -> TerminalLayoutNode.Tabs(
        id = id,
        tabs = tabs.map { TerminalLayoutNode.Tab(it.label, it.node.toPageNode(pluginId)) },
        weight = drawnWeight,
    )
    is LayoutLeaf -> when (val element = element) {
        LayoutElement.Terminal -> TerminalLayoutNode.Column(
            listOf(TerminalLayoutNode.TerminalView(), TerminalLayoutNode.SessionState(), TerminalLayoutNode.AgentBar()),
            weight = drawnWeight,
        )
        LayoutElement.Toolbar -> TerminalLayoutNode.TopBar(TopBarItem.entries, weight = drawnWeight)
        LayoutElement.SessionTabs -> TerminalLayoutNode.SessionTabs(weight = drawnWeight)
        LayoutElement.StatusLines -> TerminalLayoutNode.PluginStatus(weight = drawnWeight)
        is LayoutElement.Keys -> TerminalLayoutNode.ExtraKeys(weight = drawnWeight)
        is LayoutElement.PluginPage -> TerminalLayoutNode.PluginPage(pluginId, element.page, weight = drawnWeight)
        LayoutElement.Spacer -> TerminalLayoutNode.Spacer(weight = drawnWeight)
    }
}

private fun TerminalLayoutNode.hasDock(): Boolean = when (this) {
    is TerminalLayoutNode.KeyboardDock -> true
    is TerminalLayoutNode.Column -> children.any { it.hasDock() }
    is TerminalLayoutNode.Row -> children.any { it.hasDock() }
    is TerminalLayoutNode.Tabs -> tabs.any { it.node.hasDock() }
    is TerminalLayoutNode.Leaf -> false
}
