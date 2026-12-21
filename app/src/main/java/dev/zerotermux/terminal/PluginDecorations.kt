package dev.zerotermux.terminal

import dev.zerotermux.common.DecorationPattern
import dev.zerotermux.plugins.layout.PluginDecoration
import org.connectbot.terminal.TerminalDecorationRule
import org.connectbot.terminal.TerminalDecorations

/**
 * The rules plugins declare in terminal.decorations@1, as termlib rules. Ids carry the plugin so
 * two plugins may use the same rule id. The manifest reader has checked every pattern against
 * the linear-time syntax, so compiling one cannot fail here. A rule whose style does not go with
 * its match is left out. A tap on a rule with an action runs that action, so such a rule is
 * clickable whatever its style.
 */
internal fun pluginDecorationRules(decorations: List<PluginDecoration>): List<TerminalDecorationRule> =
    decorations.mapNotNull { (pluginId, rule) ->
        val id = "$pluginId/${rule.id}"
        val clickable = rule.style == "link" || rule.action != null
        when (rule.match) {
            "prompt" -> if (rule.style == "marker") TerminalDecorationRule.PromptMarks(id, DecorationLooks.PROMPT_MARK) else null
            "osc8-link" -> DecorationLooks.of(rule.style)?.let { TerminalDecorationRule.Osc8Links(id, it, clickable) }
            "pattern" -> DecorationLooks.of(rule.style)?.let {
                TerminalDecorationRule.Pattern(id, DecorationPattern.compile(checkNotNull(rule.pattern)), it, clickable)
            }
            else -> null
        }
    }

/**
 * These decorations with [plugin] ones on top: [plugin] is outermost plugin first, and where
 * matches overlap an earlier rule wins, so a plugin's rule beats the ones already here (the
 * session's own rendering) and an outer plugin's beats an inner one's. Rules past the renderer's
 * limit are dropped from the end, so the plugins' come first and anything else yields.
 */
internal fun TerminalDecorations.withPlugin(plugin: List<PluginDecoration>): TerminalDecorations {
    if (plugin.isEmpty()) return this
    val own = pluginDecorationRules(plugin)
    val ids = own.mapTo(HashSet()) { it.id }
    return TerminalDecorations.of((own + rules.filter { it.id !in ids }).take(TerminalDecorations.MAX_RULES))
}
