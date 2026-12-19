package dev.zerotermux.plugins.region

import org.junit.Assert.assertEquals
import org.junit.Test

class InterceptOutcomeTest {

    @Test
    fun `handing the call on unchanged is observing`() {
        val outcome: InterceptOutcome<String, Int> = InterceptOutcome.Proceed()
        assertEquals(RegionBehavior.Observe, outcome.behavior(ranRest = false))
    }

    @Test
    fun `handing the call on with new arguments is modifying them`() {
        val outcome: InterceptOutcome<String, Int> = InterceptOutcome.Proceed("changed")
        assertEquals(RegionBehavior.ModifyArgs, outcome.behavior(ranRest = false))
    }

    @Test
    fun `answering after the rest ran changes the result, answering instead of it replaces`() {
        val outcome: InterceptOutcome<String, Int> = InterceptOutcome.Return(3)
        assertEquals(RegionBehavior.ModifyResult, outcome.behavior(ranRest = true))
        assertEquals(RegionBehavior.Replace, outcome.behavior(ranRest = false))
    }

    @Test
    fun `stopping is cancelling, with the reason kept for the person`() {
        val outcome: InterceptOutcome<String, Int> = InterceptOutcome.Cancel("Disk is full")
        assertEquals(RegionBehavior.Cancel, outcome.behavior(ranRest = false))
        assertEquals("Disk is full", (outcome as InterceptOutcome.Cancel).reason)
    }

    @Test
    fun `wire names match the manifest words`() {
        assertEquals(
            listOf("observe", "modify-args", "modify-result", "cancel", "replace"),
            RegionBehavior.entries.map { it.wireName },
        )
        RegionBehavior.entries.forEach { assertEquals(it, RegionBehavior.parse(it.wireName)) }
        assertEquals(null, RegionBehavior.parse("wrap"))
        assertEquals(listOf("early", "normal", "late"), RegionOrder.entries.map { it.wireName })
        RegionOrder.entries.forEach { assertEquals(it, RegionOrder.parse(it.wireName)) }
        assertEquals(null, RegionOrder.parse("first"))
    }
}
