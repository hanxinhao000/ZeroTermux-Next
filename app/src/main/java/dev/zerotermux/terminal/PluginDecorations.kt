package dev.zerotermux.terminal

import dev.zerotermux.plugins.layout.PluginDecoration
import java.util.regex.PatternSyntaxException
import org.connectbot.terminal.TerminalDecorationRule
import org.connectbot.terminal.TerminalDecorations

/**
 * The rules plugins declare in terminal.decorations@1, as termlib rules. Ids carry the plugin so
 * two plugins may use the same rule id. A rule the renderer cannot draw is left out: a pattern
 * outside the linear-time syntax (the manifest reader only checks the platform's syntax), or a
 * style that does not go with its match.
 */
internal fun pluginDecorationRules(decorations: List<PluginDecoration>): List<TerminalDecorationRule> =
    decorations.mapNotNull { (pluginId, rule) ->
        val id = "$pluginId/${rule.id}"
        when (rule.match) {
            "prompt" -> if (rule.style == "marker") TerminalDecorationRule.PromptMarks(id, DecorationLooks.PROMPT_MARK) else null
            "osc8-link" -> DecorationLooks.of(rule.style)?.let {
                TerminalDecorationRule.Osc8Links(id, it, clickable = rule.style == "link")
            }
            "pattern" -> DecorationLooks.of(rule.style)?.let { look ->
                try {
                    TerminalDecorationRule.Pattern(id, DecorationPattern.compile(checkNotNull(rule.pattern)), look, clickable = rule.style == "link")
                } catch (_: PatternSyntaxException) {
                    null
                }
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
