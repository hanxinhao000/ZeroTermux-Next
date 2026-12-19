package dev.zerotermux.plugins

import dev.zerotermux.plugins.region.RegionBehavior
import dev.zerotermux.plugins.region.RegionChoices
import dev.zerotermux.plugins.region.RegionContracts
import dev.zerotermux.plugins.region.RegionDeclaration
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.region.RegionOrder
import dev.zerotermux.plugins.region.RegionSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginRegionPlanTest {
    private val start = RegionId("environment.start", 1)
    private val menu = RegionId("terminal.menu", 1)

    private fun declare(
        region: RegionId,
        vararg may: RegionBehavior,
        order: RegionOrder = RegionOrder.Normal,
        source: RegionSource = RegionSource.Schema3,
    ) = RegionDeclaration(region, may.toSet(), order, source, experimental = true)

    @Test
    fun everyCatalogRegionHasALabel() {
        RegionContracts.all.forEach { regionLabelRes(it.id) }
    }

    @Test
    fun orderListsOnlyRegionsWithTwoOwnPlugins() {
        val plan = buildRegionPlan(
            mapOf(
                "a" to listOf(declare(menu, RegionBehavior.ModifyResult), declare(start, RegionBehavior.Observe)),
                "b" to listOf(declare(menu, RegionBehavior.ModifyResult)),
            ),
            RegionChoices(),
        )
        assertEquals(listOf(menu), plan.orders.map { it.region })
        assertEquals(listOf("a", "b"), plan.orders.single().rows.map { it.pluginId })
    }

    @Test
    fun translatedLinksAreNotOrderable() {
        val translated = declare(menu, RegionBehavior.ModifyResult, source = RegionSource.Schema2(listOf("terminalActions")))
        val plan = buildRegionPlan(
            mapOf("a" to listOf(translated), "b" to listOf(declare(menu, RegionBehavior.ModifyResult))),
            RegionChoices(),
        )
        assertTrue(plan.orders.isEmpty())
    }

    @Test
    fun personOrderAppliesWithinATierAndTiersStayApart() {
        val plan = buildRegionPlan(
            mapOf(
                "a" to listOf(declare(menu, RegionBehavior.ModifyResult)),
                "b" to listOf(declare(menu, RegionBehavior.ModifyResult)),
                "c" to listOf(declare(menu, RegionBehavior.ModifyResult, order = RegionOrder.Early)),
            ),
            RegionChoices().withOrder(menu, listOf("b", "a")),
        )
        assertEquals(listOf("c", "b", "a"), plan.orders.single().rows.map { it.pluginId })
    }

    @Test
    fun replacersCompeteUntilThePersonChooses() {
        val declarations = mapOf(
            "a" to listOf(declare(start, RegionBehavior.Replace)),
            "b" to listOf(declare(start, RegionBehavior.Replace)),
            "c" to listOf(declare(start, RegionBehavior.Observe)),
        )
        val open = buildRegionPlan(declarations, RegionChoices())
        assertNull(open.contests.single().chosen)
        assertEquals(listOf("a", "b"), open.contestsOf("a").single().candidates)
        assertTrue(open.contestsOf("c").isEmpty())

        val settled = buildRegionPlan(declarations, RegionChoices().preferring(start, "b", listOf("a", "b")))
        assertEquals("b", settled.contests.single().chosen)
        assertEquals(listOf(start to "b"), settled.supersededBy("a"))
        assertTrue(settled.supersededBy("b").isEmpty())
    }
}
