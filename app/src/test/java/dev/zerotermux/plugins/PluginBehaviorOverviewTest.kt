package dev.zerotermux.plugins

import dev.zerotermux.plugins.region.RegionBehavior
import dev.zerotermux.plugins.region.RegionChoices
import dev.zerotermux.plugins.region.RegionDeclaration
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.region.RegionOrder
import dev.zerotermux.plugins.region.RegionPreference
import dev.zerotermux.plugins.region.RegionSource
import dev.zerotermux.plugins.region.RegionSuspension
import dev.zerotermux.plugins.region.SuspensionCause
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginBehaviorOverviewTest {
    private val start = RegionId("environment.start", 1)
    private val open = RegionId("session.open", 1)
    private val output = RegionId("session.output", 1)

    private fun declare(
        region: RegionId,
        vararg may: RegionBehavior,
        order: RegionOrder = RegionOrder.Normal,
        source: RegionSource = RegionSource.Schema3,
    ) = RegionDeclaration(region, may.toSet(), order, source, experimental = true)

    @Test
    fun `a page with nothing changed is empty`() {
        val overview = buildBehaviorOverview(
            mapOf(
                "a" to listOf(declare(start, RegionBehavior.Observe)),
                "old" to listOf(declare(open, RegionBehavior.ModifyArgs, source = RegionSource.Schema2(listOf("hooks")))),
            ),
            RegionChoices(),
            emptyList(),
        )
        assertTrue(overview.isEmpty())
    }

    @Test
    fun `regions are grouped by area and list only what goes beyond watching`() {
        val overview = buildBehaviorOverview(
            mapOf(
                "a" to listOf(declare(start, RegionBehavior.Observe, RegionBehavior.Cancel), declare(output, RegionBehavior.ModifyArgs)),
                "b" to listOf(declare(start, RegionBehavior.Observe)),
            ),
            RegionChoices(),
            emptyList(),
        )
        assertEquals(listOf(BehaviorGroup.Environment, BehaviorGroup.SessionTerminal), overview.map { it.group })
        val environment = overview.first().regions.single()
        assertEquals(start, environment.region)
        assertEquals(listOf("a"), environment.plugins.map { it.pluginId })
        assertEquals(listOf(RegionBehavior.Cancel), environment.plugins.single().behaviors)
    }

    @Test
    fun `plugins follow the chain order the person set, with the paused ones marked`() {
        val pause = RegionSuspension("b", open, SuspensionCause.Person, 5L)
        val overview = buildBehaviorOverview(
            mapOf(
                "a" to listOf(declare(open, RegionBehavior.ModifyArgs)),
                "b" to listOf(declare(open, RegionBehavior.Cancel)),
            ),
            RegionChoices(order = mapOf(open to listOf("b", "a"))),
            listOf(pause),
        )
        val region = overview.single().regions.single()
        assertTrue(region.ordered)
        assertEquals(listOf("b" to 1, "a" to 2), region.plugins.map { it.pluginId to it.position })
        assertEquals(pause, region.plugins.first().pause)
        assertNull(region.plugins.last().pause)
    }

    @Test
    fun `plugins that watch, change and replace in the same regions list together`() {
        val input = RegionId("session.input", 1)
        val overview = buildBehaviorOverview(
            mapOf(
                "adjust" to listOf(declare(start, RegionBehavior.ModifyArgs), declare(open, RegionBehavior.ModifyArgs)),
                "block" to listOf(declare(start, RegionBehavior.Cancel), declare(open, RegionBehavior.Cancel)),
                "provide" to listOf(declare(open, RegionBehavior.Replace)),
                "observe" to listOf(declare(output, RegionBehavior.Observe)),
                "rewrite" to listOf(declare(input, RegionBehavior.ModifyArgs), declare(output, RegionBehavior.ModifyArgs)),
            ),
            RegionChoices(),
            emptyList(),
        )
        assertEquals(listOf(BehaviorGroup.Environment, BehaviorGroup.SessionTerminal), overview.map { it.group })
        assertEquals(listOf(input, open, output), overview.last().regions.map { it.region })
        assertEquals(listOf("observe").size, 1)
        assertEquals(listOf("rewrite"), overview.last().regions.last().plugins.map { it.pluginId })
    }

    @Test
    fun `replacers say who provides, who was passed over and when nobody is chosen`() {
        val declarations = mapOf(
            "a" to listOf(declare(start, RegionBehavior.Replace)),
            "b" to listOf(declare(start, RegionBehavior.Replace)),
        )
        val undecided = buildBehaviorOverview(declarations, RegionChoices(), emptyList()).single().regions.single()
        assertEquals(listOf(ReplaceStanding.Undecided, ReplaceStanding.Undecided), undecided.plugins.map { it.replace })
        val chosen = buildBehaviorOverview(
            declarations,
            RegionChoices(preferences = mapOf(start to setOf(RegionPreference("b", "a")))),
            emptyList(),
        ).single().regions.single()
        assertEquals(ReplaceStanding.PassedOver, chosen.plugins.first { it.pluginId == "a" }.replace)
        assertEquals(ReplaceStanding.Provides, chosen.plugins.first { it.pluginId == "b" }.replace)
    }
}
