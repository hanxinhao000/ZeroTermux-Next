package dev.zerotermux.app

import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PluginContributions
import dev.zerotermux.plugins.PluginManifest
import dev.zerotermux.plugins.PluginRequires
import dev.zerotermux.plugins.TerminalDecorationRule
import dev.zerotermux.plugins.TerminalGesturesContribution
import dev.zerotermux.plugins.TerminalKeyboardContribution
import dev.zerotermux.plugins.TerminalToolbarContribution
import dev.zerotermux.plugins.region.RegionContracts
import dev.zerotermux.plugins.region.RegionSuspension
import dev.zerotermux.plugins.region.SuspensionCause
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalChangesTest {
    private val id = "dev.example.a"

    private fun plugin(enabled: Boolean = true, contributions: PluginContributions = PluginContributions()) = InstalledPlugin(
        manifest = PluginManifest(
            id = id,
            version = "1.0.0",
            minAppVersion = 1,
            name = LocalizedText(mapOf("en" to "A")),
            summary = LocalizedText(mapOf("en" to "")),
            description = LocalizedText(mapOf("en" to "")),
            developer = "dev",
            license = "MIT",
            sourceUrl = "https://example.com",
            environments = null,
            capabilities = emptySet(),
            modifyEnvironment = false,
            requires = PluginRequires(),
            contributions = contributions,
        ),
        previousVersion = null,
        enabled = enabled,
        environments = null,
    )

    private fun changes(
        plugin: InstalledPlugin,
        layout: String? = null,
        keys: String? = null,
        held: List<RegionSuspension> = emptyList(),
    ) = terminalChangesOf(plugin, layout, keys, held)

    @Test
    fun aPluginThatChangesNothingOffersNothing() {
        assertFalse(changes(plugin()).any)
    }

    @Test
    fun aPickedKeyLayoutOfThePluginCounts() {
        val result = changes(plugin(), keys = "$id/compact")
        assertTrue(result.keyLayout)
        assertFalse(result.layout)
        assertTrue(result.any)
    }

    @Test
    fun aPickedLayoutOfThePluginCounts() {
        val result = changes(plugin(), layout = "$id/dock")
        assertTrue(result.layout)
        assertTrue(result.any)
    }

    @Test
    fun picksOfOtherPluginsDoNotCount() {
        assertFalse(changes(plugin(), layout = "$id.other/dock", keys = "$id.other/compact").any)
        assertFalse(changes(plugin(), layout = null, keys = "").any)
    }

    @Test
    fun everyKindOfContributionCountsWhileTheRegionIsNotHeld() {
        val everything = PluginContributions(
            terminalGestures = TerminalGesturesContribution(),
            terminalKeyboard = TerminalKeyboardContribution(),
            terminalToolbar = TerminalToolbarContribution(),
            terminalDecorations = listOf(TerminalDecorationRule("d", "regex", "x", "bold", null)),
        )
        assertEquals(
            listOf(
                RegionContracts.TerminalGesture.id, RegionContracts.TerminalKeyboard.id,
                RegionContracts.TerminalToolbar.id, RegionContracts.TerminalDecorations.id,
            ),
            changes(plugin(contributions = everything)).regions,
        )
        for (region in listOf(RegionContracts.TerminalGesture.id, RegionContracts.TerminalToolbar.id)) {
            val one = PluginContributions(
                terminalGestures = TerminalGesturesContribution().takeIf { region == RegionContracts.TerminalGesture.id },
                terminalToolbar = TerminalToolbarContribution().takeIf { region == RegionContracts.TerminalToolbar.id },
            )
            assertEquals(listOf(region), changes(plugin(contributions = one)).regions)
        }
    }

    @Test
    fun restoringHoldsTheContributionsBackAndHidesTheOffer() {
        val contributions = PluginContributions(terminalKeyboard = TerminalKeyboardContribution())
        val held = listOf(RegionSuspension(id, RegionContracts.TerminalKeyboard.id, SuspensionCause.Person, 1L))
        assertTrue(changes(plugin(contributions = contributions)).any)
        assertFalse(changes(plugin(contributions = contributions), held = held).any)
        // Another plugin's pause says nothing about this one.
        val others = listOf(RegionSuspension("dev.example.b", RegionContracts.TerminalKeyboard.id, SuspensionCause.Person, 1L))
        assertTrue(changes(plugin(contributions = contributions), held = others).any)
    }

    @Test
    fun aDisabledPluginsContributionsDoNotApply() {
        val contributions = PluginContributions(terminalGestures = TerminalGesturesContribution())
        assertFalse(changes(plugin(enabled = false, contributions = contributions)).any)
        // Its picks stay listed so they can be undone.
        assertTrue(changes(plugin(enabled = false, contributions = contributions), keys = "$id/compact").any)
    }

    @Test
    fun aHeldBackPluginAddsNothingToTheInteraction() {
        val contributions = PluginContributions(terminalToolbar = TerminalToolbarContribution(remove = listOf("tab")))
        val held = listOf(RegionSuspension(id, RegionContracts.TerminalToolbar.id, SuspensionCause.Person, 1L))
        val order = { _: dev.zerotermux.plugins.region.RegionId, list: List<InstalledPlugin> -> list }
        val running = terminalInteractionFor(listOf(plugin(contributions = contributions)), null, emptyList(), order)
        val paused = terminalInteractionFor(listOf(plugin(contributions = contributions)), null, held, order)
        assertTrue(running != paused)
        assertEquals(terminalInteractionFor(emptyList(), null, emptyList(), order), paused)
    }
}
