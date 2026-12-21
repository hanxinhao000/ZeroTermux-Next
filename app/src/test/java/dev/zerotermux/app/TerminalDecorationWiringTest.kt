package dev.zerotermux.app

import androidx.compose.ui.graphics.Color
import dev.zerotermux.common.DecorationPattern
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.data.ManifestResult
import dev.zerotermux.plugins.data.parsePluginManifestV3
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.terminal.DecorationLooks
import dev.zerotermux.terminal.withPlugin
import org.connectbot.terminal.TerminalDecorationRule
import org.connectbot.terminal.TerminalDecorationStyle
import org.connectbot.terminal.TerminalDecorations
import org.connectbot.terminal.TerminalLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The path a decoration rule takes from a plugin's manifest to the renderer: the manifest reader,
 * the composed interaction of the enabled plugins and the decorations termlib draws. A break
 * anywhere on it leaves an installed decoration plugin with no effect on the terminal.
 */
class TerminalDecorationWiringTest {
    private fun manifest(id: String, rules: String, minApp: Int = 6): String = """
        {"schema": 3, "id": "$id", "version": "1.0.0", "minAppVersion": $minApp,
         "name": {"en": "Decor"}, "summary": {"en": "S"}, "description": {"en": "D"},
         "developer": "Example", "license": "Apache-2.0", "source": "https://github.com/example/decor",
         "capabilities": [],
         "intercepts": [{"region": "terminal.decorations@1", "may": ["modify-result"], "experimental": true}],
         "contributes": {"terminalDecorations": $rules}}
    """.trimIndent()

    private fun plugin(id: String, rules: String, enabled: Boolean = true): InstalledPlugin {
        val result = parsePluginManifestV3(manifest(id, rules), 6)
        assertTrue("manifest of $id: $result", result is ManifestResult.Success)
        return InstalledPlugin(
            manifest = (result as ManifestResult.Success).manifest,
            previousVersion = null,
            enabled = enabled,
            environments = null,
        )
    }

    private val ordered = { _: RegionId, list: List<InstalledPlugin> -> list }

    private fun interaction(vararg plugins: InstalledPlugin) =
        terminalInteractionFor(plugins.toList(), null, emptyList(), ordered)

    private fun line(text: String): TerminalLine {
        val cells = text.map { TerminalLine.Cell(it, fgColor = Color.White, bgColor = Color.Black) }.toMutableList()
        repeat(20 - cells.size) { cells += TerminalLine.Cell(' ', fgColor = Color.White, bgColor = Color.Black) }
        return TerminalLine(row = 0, cells = cells, semanticSegments = emptyList(), softWrapped = false)
    }

    /** One char per cell: the first letter of the matching rule's plugin-qualified id, or '.'. */
    private fun cover(decorations: TerminalDecorations, text: String): String {
        val lines = listOf(line(text))
        val row = decorations.decorate(lines).row(0)
        return (0 until 20).joinToString("") { row?.matchAt(it)?.ruleId?.substringAfter('/')?.take(1) ?: "." }
    }

    private val error = """[{"id":"err","match":"pattern","pattern":"ERROR","style":"highlight"}]"""

    @Test
    fun aManifestRuleReachesTheRenderer() {
        val decorations = TerminalDecorations.None.withPlugin(interaction(plugin("dev.example.a", error)).decorations)
        assertEquals("..eeeee.............", cover(decorations, "xxERROR"))
    }

    @Test
    fun noDecorationPluginLeavesTheRenderingAsItWas() {
        assertTrue(interaction().decorations.isEmpty())
        val own = TerminalDecorations.of(listOf(TerminalDecorationRule.Pattern("own", DecorationPattern.compile("x"), TerminalDecorationStyle(bold = true))))
        assertTrue(own.withPlugin(emptyList()) === own)
    }

    @Test
    fun aDisabledOrHeldBackPluginDrawsNothing() {
        assertTrue(interaction(plugin("dev.example.a", error, enabled = false)).decorations.isEmpty())
        val held = listOf(
            dev.zerotermux.plugins.region.RegionSuspension(
                "dev.example.a", dev.zerotermux.plugins.region.RegionContracts.TerminalDecorations.id,
                dev.zerotermux.plugins.region.SuspensionCause.Person, 1L,
            ),
        )
        assertTrue(terminalInteractionFor(listOf(plugin("dev.example.a", error)), null, held, ordered).decorations.isEmpty())
    }

    @Test
    fun theOutermostPluginWinsAnOverlapAndTheSessionsOwnRulesYield() {
        val inner = plugin("dev.example.inner", """[{"id":"in","match":"pattern","pattern":"abcd","style":"highlight"}]""")
        val outer = plugin("dev.example.outer", """[{"id":"out","match":"pattern","pattern":"cd","style":"underline"}]""")
        val own = TerminalDecorations.of(
            listOf(TerminalDecorationRule.Pattern("base", DecorationPattern.compile("abcdef"), TerminalDecorationStyle(bold = true))),
        )
        // The first plugin of the chain is the outermost.
        val composed = own.withPlugin(interaction(outer, inner).decorations)
        assertEquals("iioobb..............", cover(composed, "abcdef"))
    }

    @Test
    fun aRuleWithoutAMatchingStyleIsLeftOutAndTheOthersStay() {
        val p = plugin(
            "dev.example.a",
            """[{"id":"ok","match":"pattern","pattern":"ok","style":"underline"},
               {"id":"mark","match":"prompt","style":"marker"},
               {"id":"bad","match":"osc8-link","style":"marker"}]""",
        )
        val decorations = TerminalDecorations.None.withPlugin(interaction(p).decorations)
        assertEquals(setOf("dev.example.a/ok", "dev.example.a/mark"), decorations.rules.map { it.id }.toSet())
    }

    @Test
    fun aPatternTheLinearEngineCannotRunIsRefusedWhenTheManifestIsRead() {
        for (pattern in listOf("(?=x)x", "(a)\\1", "(?<!x)y")) {
            val result = parsePluginManifestV3(
                manifest("dev.example.a", """[{"id":"r","match":"pattern","pattern":"${pattern.replace("\\", "\\\\")}","style":"highlight"}]"""), 6,
            )
            assertTrue("$pattern: $result", result is ManifestResult.Failure)
            assertTrue(
                (result as ManifestResult.Failure).problems.any { it.path == "contributes.terminalDecorations[0].pattern" },
            )
        }
    }

    @Test
    fun aRuleWithAnActionIsClickableAndKeepsTheAction() {
        val p = plugin(
            "dev.example.a",
            """[{"id":"hash","match":"pattern","pattern":"[0-9a-f]{7}","style":"highlight",
                "action":{"kind":"send-text","text":"git show\r"}},
               {"id":"plain","match":"pattern","pattern":"zz","style":"highlight"}]""",
        )
        val found = interaction(p).decorations
        assertTrue(found.first { it.rule.id == "hash" }.rule.action != null)
        val rules = dev.zerotermux.terminal.pluginDecorationRules(found)
        fun clickable(id: String) = (rules.first { it.id.endsWith("/$id") } as TerminalDecorationRule.Pattern).clickable
        assertTrue(clickable("hash"))
        assertFalse(clickable("plain"))
    }

    @Test
    fun theHostLookIsTheOneTheRenderingEntryUses() {
        assertEquals(DecorationLooks.HIGHLIGHT, DecorationLooks.of("highlight")?.background)
    }
}
