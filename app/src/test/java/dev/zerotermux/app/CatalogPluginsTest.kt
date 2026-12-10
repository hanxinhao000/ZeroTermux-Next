package dev.zerotermux.app

import dev.zerotermux.catalog.CatalogOrigin
import dev.zerotermux.catalog.PluginItem
import dev.zerotermux.environment.PackageOrigin
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.plugins.ColorSchemeContribution
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PluginContributions
import dev.zerotermux.plugins.PluginEntry
import dev.zerotermux.plugins.PluginInstall
import dev.zerotermux.plugins.PluginManifest
import dev.zerotermux.plugins.PluginRequires
import dev.zerotermux.plugins.TerminalActionContribution
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The catalog-to-market mapping: origin tags and sharers carry over, install counts read
 * compactly, the catalog version is what an update compares against, and the market list
 * merges a catalog entry with its installed copy instead of listing it twice.
 */
class CatalogPluginsTest {

    private fun pluginManifest(
        id: String = "dev.example.plugin",
        version: String = "1.0.0",
        contributions: PluginContributions = PluginContributions(),
    ) = PluginManifest(
        id = id,
        version = version,
        minAppVersion = 1,
        name = LocalizedText(mapOf("en" to "Plugin", "zh" to "插件")),
        summary = LocalizedText(mapOf("en" to "Summary")),
        description = LocalizedText(mapOf("en" to "About")),
        developer = "dev",
        license = "MIT",
        sourceUrl = "https://example.com/src",
        feedbackUrl = "https://example.com/issues",
        environments = setOf("debian", "ubuntu"),
        capabilities = emptySet(),
        requires = PluginRequires(),
        contributions = contributions,
    )

    private fun item(
        id: String = "dev.example.plugin",
        version: String = "1.0.0",
        origin: CatalogOrigin = CatalogOrigin.Official,
        sharedBy: String? = null,
        installs: Long = 0,
        runtimes: Set<RuntimeKind>? = null,
        manifest: PluginManifest = pluginManifest(id, version),
    ) = PluginItem(
        id = id,
        origin = origin,
        version = version,
        url = "plugins/$id.ztplugin",
        sha256 = "a".repeat(64),
        size = 1234,
        chunks = null,
        sharedBy = sharedBy,
        publishedAt = null,
        runtimes = runtimes,
        manifest = manifest,
        developerVerified = true,
        installs = installs,
    )

    private fun installed(id: String, version: String, manifest: PluginManifest? = null) =
        InstalledPlugin(
            manifest = manifest ?: pluginManifest(id, version),
            previousVersion = null,
            enabled = true,
            environments = null,
        )

    @Test
    fun officialItemMapsItsTagsAndCounts() {
        val entry = item(installs = 9_600, runtimes = setOf(RuntimeKind.PRoot)).toEntry(null)
        assertEquals(PackageOrigin.Official, entry.origin)
        assertNull(entry.sharedBy)
        assertTrue(entry.verified)
        assertEquals("9.6k", entry.installs)
        assertEquals(setOf(RuntimeKind.PRoot), entry.runtimes)
        assertEquals(setOf("debian", "ubuntu"), entry.environments)
        assertTrue(entry.dataOnly)
        assertEquals("1.0.0", entry.version)
        assertNull(entry.installed)
    }

    @Test
    fun communityItemKeepsItsSharer() {
        val entry = item(origin = CatalogOrigin.Community, sharedBy = "sam").toEntry(null)
        assertEquals(PackageOrigin.Community, entry.origin)
        assertEquals("sam", entry.sharedBy)
    }

    @Test
    fun scriptedContributionsMakeTheEntryNotDataOnly() {
        val scripted = pluginManifest(
            contributions = PluginContributions(
                terminalActions = listOf(
                    TerminalActionContribution("a", LocalizedText(mapOf("en" to "A")), script = "a.sh", panel = null),
                ),
            ),
        )
        assertFalse(item(manifest = scripted).toEntry(null).dataOnly)
        val schemes = pluginManifest(
            contributions = PluginContributions(
                colorSchemes = listOf(ColorSchemeContribution("c", LocalizedText(mapOf("en" to "C")), "c.json")),
            ),
        )
        assertTrue(item(manifest = schemes).toEntry(null).dataOnly)
    }

    @Test
    fun marketMergesACatalogEntryWithItsInstall() {
        val catalog = item(version = "2.0.0")
        val local = installed("dev.example.plugin", "1.0.0")
        val entries = pluginMarketEntries(listOf(catalog), listOf(local), emptyList())
        assertEquals(1, entries.size)
        // The row advertises the catalog version while the install keeps the real one.
        assertEquals("2.0.0", entries[0].version)
        assertSame(local, entries[0].installed)
        assertTrue(entries[0].updateAvailable(PluginInstall("1.0.0", true)))
    }

    @Test
    fun marketKeepsInstalledPluginsTheCatalogDoesNotList() {
        val other = installed("dev.example.other", "1.0.0")
        val entries = pluginMarketEntries(listOf(item()), listOf(other), emptyList())
        assertEquals(listOf("dev.example.plugin", "dev.example.other"), entries.map { it.id })
        assertNull(entries[1].origin)
        assertEquals("dev.example.other", entries[1].installed?.id)
    }

    @Test
    fun marketAppendsExamplesLast() {
        val example = entry("example", origin = null)
        val entries = pluginMarketEntries(listOf(item()), emptyList(), listOf(example))
        assertEquals(listOf("dev.example.plugin", "example"), entries.map { it.id })
    }

    private fun entry(id: String, origin: PackageOrigin?) = PluginEntry(
        id = id,
        name = LocalizedText(mapOf("en" to id)),
        summary = LocalizedText(mapOf("en" to "s")),
        about = LocalizedText(mapOf("en" to "a")),
        developer = "d",
        verified = false,
        version = "1.0.0",
        installs = null,
        license = "MIT",
        sourceUrl = "https://example.com",
        feedbackUrl = null,
        icon = null,
        environments = null,
        runtimes = null,
        uiChanges = emptyList(),
        execChanges = emptyList(),
        whatsNew = null,
        installed = null,
        origin = origin,
        sharedBy = null,
        dataOnly = true,
    )

    @Test
    fun installCountsFormat() {
        assertEquals("500", formatPluginInstalls(500))
        assertEquals("9.6k", formatPluginInstalls(9_600))
        assertEquals("42k", formatPluginInstalls(42_000))
        assertEquals("1k", formatPluginInstalls(1_000))
        assertEquals("1.5M", formatPluginInstalls(1_500_000))
        assertEquals("2M", formatPluginInstalls(2_000_000))
    }

    @Test
    fun packageRequestCarriesTheCatalogFieldsAndScope() {
        val request = item(runtimes = null).toPackageRequest(setOf(1L, 2L))
        assertEquals("dev.example.plugin", request.pluginId)
        assertEquals("plugins/dev.example.plugin.ztplugin", request.url)
        assertEquals("a".repeat(64), request.sha256)
        assertEquals(1234, request.size)
        assertNull(request.chunks)
        assertEquals(setOf(1L, 2L), request.installScope)
    }
}
