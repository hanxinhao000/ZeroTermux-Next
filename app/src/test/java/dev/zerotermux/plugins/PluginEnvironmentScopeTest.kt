package dev.zerotermux.plugins

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.OsReleaseInfo
import dev.zerotermux.environment.RuntimeKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The data interfaces behind the environment-actions group and the plugin detail page's
 * settings entry: which actions an environment shows, and which environment a settings
 * panel runs in.
 */
class PluginEnvironmentScopeTest {

    private fun environment(
        id: Long,
        runtime: RuntimeKind = RuntimeKind.PRoot,
        distribution: Distribution = Distribution.Debian,
        lastUsedAt: Long? = null,
    ) = LinuxEnvironment(
        id = id,
        distribution = distribution,
        runtime = runtime,
        storage = "test",
        status = EnvironmentStatus.Stopped,
        lastUsedAt = lastUsedAt,
        osRelease = OsReleaseInfo(distribution.name.lowercase()),
    )

    private fun plugin(
        id: String = "dev.example.tools",
        enabled: Boolean = true,
        environments: Set<String>? = null,
        scope: Set<Long>? = null,
        contributions: PluginContributions = PluginContributions(),
        settings: String? = null,
    ) = InstalledPlugin(
        manifest = PluginManifest(
            id = id,
            version = "1.0.0",
            minAppVersion = 1,
            name = LocalizedText(mapOf("en" to "Tools")),
            summary = LocalizedText(mapOf("en" to "")),
            description = LocalizedText(mapOf("en" to "")),
            developer = "dev",
            license = "MIT",
            sourceUrl = "https://example.com",
            environments = environments,
            capabilities = emptySet(),
            requires = PluginRequires(),
            contributions = contributions,
            settings = settings,
        ),
        previousVersion = null,
        enabled = enabled,
        environments = scope,
    )

    private val panel = PanelContribution(
        id = "opts",
        title = LocalizedText(mapOf("en" to "Options")),
        schema = "panels/opts.json",
        script = "scripts/opts.sh",
    )

    private fun action(id: String, script: String? = null, panelId: String? = null) =
        EnvironmentActionContribution(
            id = id,
            title = LocalizedText(mapOf("en" to id)),
            script = script,
            panel = panelId,
        )

    @Test
    fun environmentActionsForListsEnabledApplicableActions() {
        val contributions = PluginContributions(
            environmentActions = listOf(
                action("clean", script = "scripts/clean.sh"),
                action("pick", panelId = "opts"),
            ),
            panels = listOf(panel),
        )
        val plugins = listOf(plugin(contributions = contributions))
        val env = environment(1)

        val actions = plugins.environmentActionsFor(env, null)
        assertEquals(2, actions.size)
        assertEquals("clean", actions[0].action.id)
        assertNull(actions[0].panel)
        assertEquals("pick", actions[1].action.id)
        assertEquals(panel, actions[1].panel)
    }

    @Test
    fun environmentActionsForFiltersByEnabledScopeAndRuntime() {
        val contributions = PluginContributions(
            environmentActions = listOf(action("clean", script = "s.sh")),
        )
        val disabled = plugin(id = "dev.example.off", enabled = false, contributions = contributions)
        val scoped = plugin(id = "dev.example.scoped", scope = setOf(2L), contributions = contributions)
        val debianOnly = plugin(
            id = "dev.example.debian",
            environments = setOf("debian"),
            contributions = contributions,
        )
        val plugins = listOf(disabled, scoped, debianOnly)

        // Disabled plugins and plugins scoped away from this environment stay out.
        assertEquals(
            listOf("dev.example.debian"),
            plugins.environmentActionsFor(environment(1), null).map { it.plugin.id },
        )
        // The scoped plugin shows in the environment it was enabled for; the
        // Debian-only plugin does not because this environment is Ubuntu.
        assertEquals(
            listOf("dev.example.scoped"),
            plugins.environmentActionsFor(environment(2, distribution = Distribution.Ubuntu), null)
                .map { it.plugin.id },
        )
        // A runtime without a script host shows nothing, even for an applicable plugin.
        assertTrue(
            plugins.environmentActionsFor(environment(3, runtime = RuntimeKind.Avf), null).isEmpty(),
        )
        // A declared distribution mismatch hides the actions too.
        assertTrue(
            plugins.environmentActionsFor(environment(4, distribution = Distribution.Ubuntu), null)
                .none { it.plugin.id == "dev.example.debian" },
        )
    }

    @Test
    fun environmentActionsForSkipsEntriesWithNeitherTarget() {
        val contributions = PluginContributions(
            environmentActions = listOf(action("empty")),
        )
        assertTrue(listOf(plugin(contributions = contributions)).environmentActionsFor(environment(1), null).isEmpty())
    }

    @Test
    fun settingsPicksTheMostRecentlyUsedApplicableEnvironment() {
        val contributions = PluginContributions(panels = listOf(panel))
        val p = plugin(contributions = contributions, settings = "opts")
        val environments = listOf(
            environment(1, lastUsedAt = 100L),
            environment(2, lastUsedAt = 300L),
            environment(3, lastUsedAt = 200L),
        )

        val settings = p.settings(environments, { null }) { true }
        assertEquals(panel, settings!!.panel)
        assertEquals(2L, settings.environment.id)
    }

    @Test
    fun settingsHidesWithoutAQualifiedEnvironment() {
        val contributions = PluginContributions(panels = listOf(panel))
        val p = plugin(contributions = contributions, settings = "opts")

        // No environment was ever used.
        assertNull(p.settings(listOf(environment(1), environment(2)), { null }) { true })
        // Used environments that cannot host scripts do not qualify.
        val avf = environment(3, runtime = RuntimeKind.Avf, lastUsedAt = 100L)
        val proot = environment(4, lastUsedAt = 50L)
        assertEquals(
            4L,
            p.settings(listOf(avf, proot), { null }) { it.runtime == RuntimeKind.PRoot }!!.environment.id,
        )
        assertNull(p.settings(listOf(avf), { null }) { true })
        // The caller's file check gates too: no files, no settings entry.
        assertNull(p.settings(listOf(environment(5, lastUsedAt = 100L)), { null }) { false })
        // A disabled plugin has no settings entry.
        assertNull(
            plugin(enabled = false, contributions = contributions, settings = "opts")
                .settings(listOf(environment(1, lastUsedAt = 1L)), { null }) { true },
        )
        // And a plugin without the settings field has none either.
        assertNull(
            plugin(contributions = contributions)
                .settings(listOf(environment(1, lastUsedAt = 1L)), { null }) { true },
        )
    }

    @Test
    fun settingsHonoursThePluginsEnvironmentScope() {
        val contributions = PluginContributions(panels = listOf(panel))
        val p = plugin(contributions = contributions, settings = "opts", scope = setOf(2L))
        val environments = listOf(
            environment(1, lastUsedAt = 300L),
            environment(2, lastUsedAt = 100L),
        )
        assertEquals(2L, p.settings(environments, { null }) { true }!!.environment.id)
    }
}
