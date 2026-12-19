package dev.zerotermux.plugins

import dev.zerotermux.plugins.region.RegionBehavior
import dev.zerotermux.plugins.region.RegionContracts
import dev.zerotermux.plugins.region.RegionDeclaration
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.region.RegionOrder
import dev.zerotermux.plugins.region.RegionSensitivity
import dev.zerotermux.plugins.region.RegionSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginBehaviorChangesTest {
    private fun declare(name: String, vararg may: RegionBehavior) = RegionDeclaration(
        region = RegionId(name, 1),
        may = may.toSet(),
        order = RegionOrder.Normal,
        source = RegionSource.Schema3,
        experimental = true,
    )

    private fun pairs(lines: List<BehaviorLine>) = lines.map { it.region.name to it.behavior }

    @Test
    fun everyOfferedBehaviorHasASentence() {
        for (contract in RegionContracts.all) {
            for (behavior in contract.behaviors.keys) {
                assertNotNull("${contract.id} $behavior", behaviorTextRes(contract.id, behavior))
            }
        }
    }

    @Test
    fun everyCatalogRegionHasAGroup() {
        val all = RegionContracts.all.map { declare(it.id.name, *it.behaviors.keys.toTypedArray()) }
        assertEquals(RegionContracts.all.sumOf { it.behaviors.size }, behaviorLines(all).size)
    }

    @Test
    fun linesFollowCatalogThenBehaviorOrder() {
        val lines = behaviorLines(
            listOf(
                declare("session.open", RegionBehavior.Cancel, RegionBehavior.Observe),
                declare("environment.start", RegionBehavior.Observe),
            ),
        )
        assertEquals(
            listOf(
                "environment.start" to RegionBehavior.Observe,
                "session.open" to RegionBehavior.Observe,
                "session.open" to RegionBehavior.Cancel,
            ),
            pairs(lines),
        )
    }

    @Test
    fun linesCarrySensitivityFromTheContract() {
        val lines = behaviorLines(
            listOf(
                declare("environment.start", RegionBehavior.Observe, RegionBehavior.ModifyArgs),
                declare("session.output", RegionBehavior.Observe),
            ),
        )
        assertEquals(
            listOf(RegionSensitivity.Normal, RegionSensitivity.Sensitive, RegionSensitivity.HighRisk),
            lines.map { it.sensitivity },
        )
        assertEquals(listOf(false, false, true), lines.map { it.highRisk })
        assertEquals(RegionSensitivity.HighRisk, lines.highestSensitivity())
        assertEquals(null, emptyList<BehaviorLine>().highestSensitivity())
    }

    @Test
    fun experimentalBehaviorIsMarked() {
        val lines = behaviorLines(
            listOf(declare("session.output", RegionBehavior.Observe, RegionBehavior.ModifyArgs)),
        )
        assertEquals(listOf(false, true), lines.map { it.experimental })
    }

    @Test
    fun groupsFollowDisplayOrderAndDropEmptyOnes() {
        val groups = behaviorGroups(
            behaviorLines(
                listOf(
                    declare("settings.entries", RegionBehavior.ModifyResult),
                    declare("terminal.menu", RegionBehavior.ModifyResult),
                    declare("session.close", RegionBehavior.Observe),
                    declare("environment.create", RegionBehavior.Observe),
                    declare("plugin.settings", RegionBehavior.ModifyResult),
                    declare("home.entries", RegionBehavior.ModifyResult),
                ),
            ),
        )
        assertEquals(
            listOf(
                BehaviorGroup.Environment,
                BehaviorGroup.SessionTerminal,
                BehaviorGroup.Plugin,
                BehaviorGroup.Settings,
            ),
            groups.map { it.group },
        )
        assertEquals(listOf("session.close", "terminal.menu"), groups[1].lines.map { it.region.name })
        assertEquals(listOf("home.entries", "settings.entries"), groups[3].lines.map { it.region.name }.sorted())
    }

    @Test
    fun schema2ToSchema3ListsEverythingAsNew() {
        val new = listOf(
            declare("environment.start", RegionBehavior.Observe),
            declare("terminal.menu", RegionBehavior.ModifyResult),
        )
        assertEquals(behaviorLines(new), addedBehaviorLines(null, new))
    }

    @Test
    fun schema3UpdateListsOnlyNewRegionsAndStrongerBehaviors() {
        val old = listOf(
            declare("session.open", RegionBehavior.Observe),
            declare("terminal.menu", RegionBehavior.ModifyResult),
        )
        val new = listOf(
            declare("session.open", RegionBehavior.Observe, RegionBehavior.Cancel),
            declare("terminal.menu", RegionBehavior.ModifyResult),
            declare("session.output", RegionBehavior.Observe),
        )
        assertEquals(
            listOf("session.open" to RegionBehavior.Cancel, "session.output" to RegionBehavior.Observe),
            pairs(addedBehaviorLines(old, new)),
        )
    }

    @Test
    fun unchangedOrReducedDeclarationsAddNothing() {
        val old = listOf(declare("session.open", RegionBehavior.Observe, RegionBehavior.Cancel))
        val new = listOf(declare("session.open", RegionBehavior.Observe))
        assertTrue(addedBehaviorLines(old, new).isEmpty())
        assertTrue(addedBehaviorLines(old, old).isEmpty())
    }
}
