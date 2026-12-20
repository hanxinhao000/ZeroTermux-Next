package dev.zerotermux.plugins.data

import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PluginContributions
import dev.zerotermux.plugins.PluginManifest
import dev.zerotermux.plugins.PluginRequires
import dev.zerotermux.plugins.region.CallMark
import dev.zerotermux.plugins.region.CallMarkKind
import dev.zerotermux.plugins.region.RegionBehavior
import dev.zerotermux.plugins.region.RegionContracts
import dev.zerotermux.plugins.region.RegionDeclaration
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.region.RegionOrder
import dev.zerotermux.plugins.region.RegionSource
import dev.zerotermux.plugins.region.SessionPluginAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the terminal's plugin mark lists for one session, from registrations, pauses and call marks. */
class PluginSessionMarksTest {

    private val output = RegionContracts.SessionOutput.id
    private val layout = RegionContracts.TerminalLayout.id
    private val open = RegionContracts.SessionOpen.id

    private fun plugin(id: String) = InstalledPlugin(
        manifest = PluginManifest(
            id = id, version = "1.0.0", minAppVersion = 5,
            name = LocalizedText(mapOf("en" to id)), summary = LocalizedText(mapOf("en" to "s")),
            description = LocalizedText(mapOf("en" to "d")), developer = "x", license = "Apache-2.0",
            sourceUrl = "https://example.com", environments = null, capabilities = emptySet(),
            requires = PluginRequires(), contributions = PluginContributions(), schema = 3,
        ),
        previousVersion = null, enabled = true, environments = null,
    )

    private class Fixture(val plugins: List<InstalledPlugin>) {
        val registry = PluginRegionRegistry()
        val streams = PluginSessionStreams(registry, { null }, { plugins }, repairMode = { false })

        fun register(pluginId: String, region: RegionId, vararg behaviors: RegionBehavior, sessions: Set<Long>? = null) {
            registry.declare(
                pluginId, 0L,
                listOf(RegionDeclaration(region, behaviors.toSet(), RegionOrder.Normal, RegionSource.Schema3, experimental = true)),
            )
            registry.register(pluginId, region, behaviors.toSet(), environmentId = 7, sessions = sessions)
        }

        fun marks(calls: List<CallMark> = emptyList()) = sessionPluginMarks(7, 12, registry, streams, calls, plugins)
    }

    @Test
    fun `a session nothing acts on has no mark`() {
        val marks = Fixture(listOf(plugin("a"))).marks()
        assertFalse(marks.visible)
        assertFalse(marks.reading)
    }

    @Test
    fun `reading output lights the dot and changing the terminal lists the region`() {
        val fixture = Fixture(listOf(plugin("a"), plugin("b")))
        fixture.register("a", output, RegionBehavior.Observe)
        fixture.register("b", layout, RegionBehavior.ModifyResult)
        val marks = fixture.marks()
        assertTrue(marks.visible)
        assertTrue(marks.reading)
        assertEquals(listOf(SessionPluginAction.Reads), marks.entries.first { it.pluginId == "a" }.actions)
        assertEquals(listOf(SessionPluginAction.Changes(layout)), marks.entries.first { it.pluginId == "b" }.actions)
    }

    @Test
    fun `a link that reaches other sessions only does not show here`() {
        val fixture = Fixture(listOf(plugin("a")))
        fixture.register("a", output, RegionBehavior.Observe, sessions = setOf(99L))
        assertFalse(fixture.marks().visible)
    }

    @Test
    fun `a plugin paused in the session stays listed, marked paused and no longer reading`() {
        val fixture = Fixture(listOf(plugin("a")))
        fixture.register("a", output, RegionBehavior.Observe)
        fixture.streams.pauseInSession("a", 12)
        val marks = fixture.marks()
        assertTrue(marks.entries.single().paused)
        assertFalse(marks.reading)
        fixture.streams.resumeInSession("a", 12)
        assertTrue(fixture.marks().reading)
    }

    @Test
    fun `a changed opening is listed under the plugin that changed it, a blocked one is not`() {
        val fixture = Fixture(listOf(plugin("a"), plugin("b")))
        val adjusted = CallMark(open, 7, 12, "inv-1", CallMarkKind.Adjusted, listOf("a"))
        val blocked = CallMark(open, 7, 12, "inv-2", CallMarkKind.Blocked, listOf("b"), "no")
        val marks = fixture.marks(listOf(adjusted, blocked))
        assertEquals(listOf("a"), marks.entries.map { it.pluginId })
        assertEquals(listOf(SessionPluginAction.Opened(CallMarkKind.Adjusted, "inv-1")), marks.entries.single().actions)
    }
}
