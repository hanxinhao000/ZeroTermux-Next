package dev.zerotermux.plugins

import dev.zerotermux.environment.PluginRuntimeRef
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The runtimes installed plugins offer the creation flow and environment labels: enabled
 * plugins only for the picker, every installed plugin for name resolution, each contribution
 * carrying its ref and the unresolved names.
 */
class PluginRuntimeContributionsTest {

    private fun runtime(id: String, name: String = "Runtime $id") = RuntimeContribution(
        id = id,
        name = LocalizedText(mapOf("en" to name, "zh" to "$name-zh")),
        create = "scripts/$id/create.sh",
        start = "scripts/$id/start.sh",
        stop = "scripts/$id/stop.sh",
        status = "scripts/$id/status.sh",
    )

    private fun plugin(
        id: String,
        enabled: Boolean,
        runtimes: List<RuntimeContribution>,
    ) = InstalledPlugin(
        manifest = PluginManifest(
            id = id,
            version = "1.0.0",
            minAppVersion = 1,
            name = LocalizedText(mapOf("en" to "Plugin $id")),
            summary = LocalizedText(mapOf("en" to "")),
            description = LocalizedText(mapOf("en" to "")),
            developer = "dev",
            license = "MIT",
            sourceUrl = "https://example.com",
            environments = null,
            capabilities = emptySet(),
            requires = PluginRequires(),
            contributions = PluginContributions(runtimes = runtimes),
        ),
        previousVersion = null,
        enabled = enabled,
        environments = null,
    )

    @Test
    fun enabledOnlyLimitsThePickerToEnabledPlugins() {
        val plugins = listOf(
            plugin("dev.example.on", enabled = true, runtimes = listOf(runtime("alpha"))),
            plugin("dev.example.off", enabled = false, runtimes = listOf(runtime("beta"))),
        )

        assertEquals(
            listOf(PluginRuntimeRef("dev.example.on", "alpha")),
            plugins.runtimeContributions(enabledOnly = true).map { it.ref },
        )
        // Names still resolve for a disabled plugin's environments.
        assertEquals(
            setOf(PluginRuntimeRef("dev.example.on", "alpha"), PluginRuntimeRef("dev.example.off", "beta")),
            plugins.runtimeContributions(enabledOnly = false).map { it.ref }.toSet(),
        )
    }

    @Test
    fun contributionsCarryRefsAndUnresolvedNames() {
        val plugins = listOf(plugin("dev.example.multi", enabled = true, runtimes = listOf(runtime("one"), runtime("two"))))

        val contributions = plugins.runtimeContributions(enabledOnly = true)

        assertEquals(2, contributions.size)
        assertEquals(PluginRuntimeRef("dev.example.multi", "one"), contributions[0].ref)
        assertEquals(LocalizedText(mapOf("en" to "Runtime one", "zh" to "Runtime one-zh")), contributions[0].name)
        assertEquals(LocalizedText(mapOf("en" to "Plugin dev.example.multi")), contributions[0].pluginName)
        assertEquals(PluginRuntimeRef("dev.example.multi", "two"), contributions[1].ref)
    }
}
