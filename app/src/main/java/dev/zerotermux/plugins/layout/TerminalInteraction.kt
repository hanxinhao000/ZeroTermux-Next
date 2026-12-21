package dev.zerotermux.plugins.layout

import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PluginIcon
import dev.zerotermux.plugins.TerminalAction
import dev.zerotermux.plugins.TerminalDecorationRule
import dev.zerotermux.plugins.TerminalGesturesContribution
import dev.zerotermux.plugins.TerminalKeyboardContribution
import dev.zerotermux.plugins.TerminalToolbarContribution

/** One plugin's changes to terminal.gesture@1, terminal.keyboard@1 and terminal.toolbar@1. */
internal data class TerminalInteractionChanges(
    val pluginId: String,
    val gestures: TerminalGesturesContribution? = null,
    val keyboard: TerminalKeyboardContribution? = null,
    val toolbar: TerminalToolbarContribution? = null,
    val decorations: List<TerminalDecorationRule> = emptyList(),
)

/** A decoration rule of terminal.decorations@1 with the plugin that declared it. */
internal data class PluginDecoration(val pluginId: String, val rule: TerminalDecorationRule)

/** A gesture or key a plugin rebound; a null [action] takes the default response away. */
internal data class TerminalBinding(val pluginId: String, val action: TerminalAction?)

/** One item of the terminal's toolbar after the plugins' changes, in reading order. */
internal sealed interface ToolbarEntry {
    /** One of the app's own items, by its toolbar id ([APP_TOOLBAR_IDS]). */
    data class App(val id: String) : ToolbarEntry

    /** An item [pluginId] added; the host draws it and runs [action] on a press. */
    data class Plugin(
        val pluginId: String,
        val id: String,
        val label: LocalizedText,
        val icon: PluginIcon?,
        val action: TerminalAction,
    ) : ToolbarEntry
}

/** The app's own toolbar items by the ids terminal.toolbar@1 names them with, in their default order. */
internal val APP_TOOLBAR_IDS = listOf("back", "title", "keyboard", "sessions", "ai", "paste", "menu")

/**
 * What the terminal's gestures, keys and toolbar do after every applicable plugin's changes
 * (protocol 3 spec 6.6). [compose] starts from the defaults and applies the plugins from the
 * innermost to the outermost link, so on a conflict the outer one wins. With no changes at all
 * it is [None], and the terminal behaves exactly as it does without plugins.
 */
internal data class TerminalInteraction(
    /** Rebound gestures by contract name (`tap`, `double-tap`, `long-press`, `swipe-*`, `pinch`). */
    val gestures: Map<String, TerminalBinding> = emptyMap(),
    /** Characters a word selection also takes as part of a word. */
    val wordCharacters: String = "",
    /** False keeps the soft keyboard down when the terminal opens, until the person asks for it. */
    val showKeyboardOnOpen: Boolean = true,
    /** Rebound keys by [canonicalKey] name. */
    val keys: Map<String, TerminalBinding> = emptyMap(),
    private val toolbarChanges: List<Pair<String, TerminalToolbarContribution>> = emptyList(),
    /** Decoration rules, outermost plugin first: where matches overlap the earlier rule wins. */
    val decorations: List<PluginDecoration> = emptyList(),
    /** Changes that named something absent and were left out, for the run record. */
    val ignored: List<String> = emptyList(),
) {
    /** The toolbar: [base] (the app's items the layout shows, by toolbar id) with the plugins' changes. */
    fun toolbar(base: List<String>): ToolbarComposition {
        val entries = base.mapTo(mutableListOf<ToolbarEntry>()) { ToolbarEntry.App(it) }
        val ignored = mutableListOf<String>()
        for ((pluginId, change) in toolbarChanges) {
            fun find(id: String): Int = entries.indexOfFirst {
                (it is ToolbarEntry.App && it.id == id) || (it is ToolbarEntry.Plugin && it.pluginId == pluginId && it.id == id)
            }
            fun insertAfter(after: String?, entry: ToolbarEntry): Boolean {
                if (after == null) {
                    entries.add(0, entry)
                    return true
                }
                val at = find(after)
                if (at < 0) return false
                entries.add(at + 1, entry)
                return true
            }
            change.remove.forEach { id ->
                val at = find(id)
                if (at < 0) ignored += "$pluginId: toolbar remove $id" else entries.removeAt(at)
            }
            change.move.forEach { move ->
                val at = find(move.id)
                if (at < 0) {
                    ignored += "$pluginId: toolbar move ${move.id}"
                    return@forEach
                }
                val entry = entries.removeAt(at)
                if (!insertAfter(move.after, entry)) {
                    entries.add(at, entry)
                    ignored += "$pluginId: toolbar move ${move.id} after ${move.after}"
                }
            }
            change.add.forEach { add ->
                val entry = ToolbarEntry.Plugin(pluginId, add.id, add.label, add.icon, add.action)
                if (!insertAfter(add.after, entry)) {
                    // An add whose anchor is gone still shows, at the end, so the item stays reachable.
                    entries += entry
                    ignored += "$pluginId: toolbar add ${add.id} after ${add.after}"
                }
            }
        }
        return ToolbarComposition(entries, ignored)
    }

    companion object {
        val None = TerminalInteraction()

        /**
         * Each list ordered from the innermost link to the outermost, one per region, since the
         * person orders each region's plugins on its own; one list serves all four when the
         * order is the same.
         */
        fun compose(
            gestures: List<TerminalInteractionChanges>,
            keyboard: List<TerminalInteractionChanges> = gestures,
            toolbar: List<TerminalInteractionChanges> = gestures,
            decorations: List<TerminalInteractionChanges> = gestures,
        ): TerminalInteraction {
            if (gestures.all { it.gestures == null } && keyboard.all { it.keyboard == null } && toolbar.all { it.toolbar == null } &&
                decorations.all { it.decorations.isEmpty() }
            ) {
                return None
            }
            val bound = linkedMapOf<String, TerminalBinding>()
            val keys = linkedMapOf<String, TerminalBinding>()
            var wordCharacters = ""
            var showOnOpen = true
            val ignored = mutableListOf<String>()
            gestures.forEach { change ->
                change.gestures?.let { g ->
                    g.bindings.forEach { bound[it.gesture] = TerminalBinding(change.pluginId, it.action) }
                    g.wordCharacters?.let { wordCharacters = it }
                }
            }
            keyboard.forEach { change ->
                change.keyboard?.let { k ->
                    k.showOnOpen?.let { showOnOpen = it }
                    k.keys.forEach { binding ->
                        val key = canonicalKey(binding.key)
                        if (key == null) {
                            ignored += "${change.pluginId}: key ${binding.key}"
                        } else if (binding.action == null) {
                            // Null gives the key back its default handling, undoing an inner plugin's binding.
                            keys.remove(key)
                        } else {
                            keys[key] = TerminalBinding(change.pluginId, binding.action)
                        }
                    }
                }
            }
            return TerminalInteraction(
                gestures = bound,
                wordCharacters = wordCharacters,
                showKeyboardOnOpen = showOnOpen,
                keys = keys,
                toolbarChanges = toolbar.mapNotNull { c -> c.toolbar?.let { c.pluginId to it } },
                decorations = decorations.asReversed().flatMap { c -> c.decorations.map { PluginDecoration(c.pluginId, it) } },
                ignored = ignored,
            )
        }
    }
}

/** The composed toolbar and the changes that named an item it does not have. */
internal data class ToolbarComposition(val entries: List<ToolbarEntry>, val ignored: List<String>)

/** Modifier order of [canonicalKey]; plugins may write them in any order. */
internal val KEY_MODIFIERS = listOf("ctrl", "alt", "shift", "meta")

/**
 * The key name in one spelling: modifiers in [KEY_MODIFIERS] order, then the key, so
 * `alt+ctrl+k` and `ctrl+alt+k` are one binding. Null for a name without a key or with a
 * repeated modifier; the manifest reader already refuses those, this keeps the host honest.
 */
internal fun canonicalKey(name: String): String? {
    val parts = name.split('+')
    // "+" itself is not a key name, so a trailing or doubled "+" is malformed.
    if (parts.any { it.isEmpty() }) return null
    val key = parts.last()
    if (key in KEY_MODIFIERS) return null
    val modifiers = parts.dropLast(1)
    if (modifiers.toSet().size != modifiers.size || modifiers.any { it !in KEY_MODIFIERS }) return null
    return (KEY_MODIFIERS.filter { it in modifiers } + key).joinToString("+")
}
