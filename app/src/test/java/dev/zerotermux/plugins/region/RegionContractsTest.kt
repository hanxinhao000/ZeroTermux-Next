package dev.zerotermux.plugins.region

import dev.zerotermux.plugins.region.RegionBehavior.Cancel
import dev.zerotermux.plugins.region.RegionBehavior.ModifyArgs
import dev.zerotermux.plugins.region.RegionBehavior.ModifyResult
import dev.zerotermux.plugins.region.RegionBehavior.Observe
import dev.zerotermux.plugins.region.RegionBehavior.Replace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RegionContractsTest {

    private val all = RegionContracts.all
    private fun contract(id: String): RegionContract =
        checkNotNull(RegionContracts.catalog.find(checkNotNull(RegionId.parse(id)))) { "no contract $id" }

    private val firstBatchBehavior = listOf(
        "environment.create@1", "environment.start@1", "environment.stop@1",
        "session.open@1", "session.close@1", "session.output@1",
    )
    private val firstBatchSurfaces = listOf(
        "terminal.menu@1", "terminal.keys@1", "terminal.status@1", "terminal.colorScheme@1",
        "environment.details@1", "plugin.settings@1", "home.entries@1",
    )
    private val terminalSkeletons = listOf(
        "terminal.layout@1", "terminal.gesture@1", "terminal.keyboard@1", "terminal.toolbar@1",
        "terminal.decorations@1", "terminal.render@1", "session.input@1",
    )

    @Test
    fun `the catalog holds the first batch, the end of settings and the terminal skeletons`() {
        val expected = firstBatchBehavior + firstBatchSurfaces + "settings.entries@1" + terminalSkeletons
        assertEquals(expected.toSet(), all.map { it.id.toString() }.toSet())
        assertEquals(expected.size, all.size)
    }

    @Test
    fun `ids parse back and lookups find the same contract`() {
        all.forEach { contract ->
            assertEquals(contract.id, RegionId.parse(contract.id.toString()))
            assertSame(contract, RegionContracts.catalog.find(contract.id))
            assertTrue(RegionContracts.catalog.knowsName(contract.id.name))
        }
        assertNull(RegionContracts.catalog.find(RegionId("environment.start", 2)))
        assertFalse(RegionContracts.catalog.knowsName("environment.export"))
    }

    @Test
    fun `a catalog refuses the same id twice`() {
        assertThrows(IllegalArgumentException::class.java) {
            RegionCatalog(listOf(RegionContracts.SessionClose, RegionContracts.SessionClose))
        }
    }

    @Test
    fun `only the terminal skeletons are experimental regions`() {
        assertEquals(terminalSkeletons.toSet(), all.filter { it.experimental }.map { it.id.toString() }.toSet())
    }

    @Test
    fun `synchronous output rewriting is experimental inside the stable output region`() {
        val output = contract("session.output@1")
        assertFalse(output.experimental)
        assertFalse(output.isExperimental(Observe))
        assertTrue(output.isExperimental(ModifyArgs))
        val stableBehaviorsElsewhere = all.filter { it.id != output.id }
            .flatMap { region -> region.behaviors.values }
            .none { it.experimental }
        assertTrue("no other stable region has experimental behaviors", stableBehaviorsElsewhere)
    }

    @Test
    fun `behavior regions offer what the research tables allow`() {
        val expected = mapOf(
            "environment.create@1" to setOf(Observe, ModifyArgs, Cancel),
            "environment.start@1" to setOf(Observe, ModifyArgs, Cancel, Replace),
            "environment.stop@1" to setOf(Observe, Replace),
            "session.open@1" to setOf(Observe, ModifyArgs, Cancel, Replace),
            "session.close@1" to setOf(Observe),
            "session.output@1" to setOf(Observe, ModifyArgs),
            "session.input@1" to setOf(Observe, ModifyArgs, Cancel, Replace),
        )
        expected.forEach { (id, behaviors) ->
            assertEquals(id, behaviors, contract(id).behaviors.keys)
        }
    }

    @Test
    fun `categories limit what a region can offer`() {
        all.forEach { contract ->
            assertTrue("${contract.id} offers nothing", contract.behaviors.isNotEmpty())
            when (contract.category) {
                RegionCategory.Notification ->
                    assertEquals("${contract.id}", setOf(Observe), contract.behaviors.keys)
                RegionCategory.Surface ->
                    assertEquals("${contract.id}", setOf(ModifyResult), contract.behaviors.keys)
                RegionCategory.Blocking, RegionCategory.Streaming -> Unit
            }
        }
        assertEquals(
            (firstBatchSurfaces + "settings.entries@1" + terminalSkeletons - "session.input@1").toSet(),
            all.filter { it.category == RegionCategory.Surface }.map { it.id.toString() }.toSet(),
        )
        assertEquals(RegionCategory.Streaming, contract("session.output@1").category)
        assertEquals(RegionCategory.Streaming, contract("session.input@1").category)
        assertEquals(RegionCategory.Notification, contract("session.close@1").category)
    }

    @Test
    fun `changeable fields exist exactly when the matching behavior is offered`() {
        all.forEach { contract ->
            val changeableArgs = contract.args.any { it.access != RegionFieldAccess.ReadOnly }
            val changeableResult = contract.result.any { it.access != RegionFieldAccess.ReadOnly }
            assertEquals("${contract.id} args", ModifyArgs in contract.behaviors, changeableArgs)
            assertEquals("${contract.id} result", ModifyResult in contract.behaviors, changeableResult)
        }
    }

    @Test
    fun `only lists and maps are append-only`() {
        all.flatMap { it.args + it.result }
            .filter { it.access == RegionFieldAccess.AppendOnly }
            .forEach { field ->
                assertTrue(field.name, field.type is RegionType.ListOf || field.type == RegionType.TextMap)
            }
    }

    @Test
    fun `field names are lower camel case and unique within each record`() {
        val camel = Regex("[a-z][a-zA-Z0-9]*")
        fun check(where: String, fields: List<RegionField>) {
            assertEquals("$where repeats a field", fields.size, fields.map { it.name }.toSet().size)
            fields.forEach { field ->
                assertTrue("$where.${field.name}", camel.matches(field.name))
                assertTrue("$where.${field.name} has no description", field.description.isNotBlank())
                nestedFields(field.type).forEach { check("$where.${field.name}", it) }
            }
        }
        all.forEach { contract ->
            check("${contract.id} args", contract.args)
            check("${contract.id} result", contract.result)
        }
    }

    @Test
    fun `sensitivity follows the research examples`() {
        assertEquals(RegionSensitivity.Normal, contract("environment.start@1").behaviors.getValue(Observe).sensitivity)
        assertEquals(RegionSensitivity.Sensitive, contract("session.open@1").behaviors.getValue(ModifyArgs).sensitivity)
        assertEquals(RegionSensitivity.HighRisk, contract("session.output@1").behaviors.getValue(Observe).sensitivity)
        assertEquals(RegionSensitivity.HighRisk, contract("session.output@1").sensitivity)
        contract("session.input@1").behaviors.forEach { (behavior, terms) ->
            assertEquals("session.input $behavior", RegionSensitivity.HighRisk, terms.sensitivity)
        }
        all.filter { it.category == RegionCategory.Surface }.forEach {
            assertEquals("${it.id}", RegionSensitivity.Normal, it.sensitivity)
        }
    }

    @Test
    fun `agents keep their protections wherever terminal content flows`() {
        assertTrue(RegionInvariant.AgentInputUntouched in contract("session.input@1").invariants)
        assertTrue(RegionInvariant.RealOutputForAgents in contract("session.output@1").invariants)
        listOf("session.output@1", "terminal.layout@1", "terminal.decorations@1").forEach {
            assertTrue(it, RegionInvariant.AgentConfirmationProtected in contract(it).invariants)
        }
        all.filter { it.id.domain == "session" }.forEach {
            assertTrue("${it.id}", RegionInvariant.LocalSessionsOnly in it.invariants)
        }
        assertTrue(RegionInvariant.PersonOpenedSessionsOnly in contract("session.open@1").invariants)
    }

    @Test
    fun `the terminal layout keeps every way back to the default terminal`() {
        val layout = contract("terminal.layout@1").invariants
        listOf(
            RegionInvariant.LayoutRenderableOnly,
            RegionInvariant.LayoutFallsBack,
            RegionInvariant.RestoreOutsideTerminal,
            RegionInvariant.SessionViewKept,
            RegionInvariant.RemoteWebDefaultLayout,
            RegionInvariant.UserSelectsOne,
        ).forEach { assertTrue("$it", it in layout) }
    }

    @Test
    fun `the user's stop and close cannot be held up`() {
        assertTrue(RegionInvariant.StopAlwaysHappens in contract("environment.stop@1").invariants)
        assertFalse(Cancel in contract("environment.stop@1").behaviors)
        assertFalse(ModifyArgs in contract("environment.stop@1").behaviors)
        assertTrue(RegionInvariant.CloseAlwaysHappens in contract("session.close@1").invariants)
    }

    @Test
    fun `every surface is drawn by the host and every invariant is used once per region at most`() {
        all.filter { it.category == RegionCategory.Surface }.forEach {
            assertTrue("${it.id}", RegionInvariant.HostDraws in it.invariants)
        }
        all.forEach { assertEquals("${it.id}", it.invariants.size, it.invariants.toSet().size) }
        val used = all.flatMap { it.invariants }.toSet()
        assertEquals("invariants no region uses", emptySet<RegionInvariant>(), RegionInvariant.entries.toSet() - used)
    }

    private fun nestedFields(type: RegionType): List<List<RegionField>> = when (type) {
        is RegionType.Record -> listOf(type.fields)
        is RegionType.ListOf -> nestedFields(type.item)
        else -> emptyList()
    }
}
