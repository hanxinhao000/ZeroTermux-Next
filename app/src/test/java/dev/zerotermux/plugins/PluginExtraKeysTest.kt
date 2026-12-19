package dev.zerotermux.plugins

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.OsReleaseInfo
import dev.zerotermux.environment.RuntimeKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which appended keys reach a terminal: text keys need only the plugin, the rest need scripts. */
class PluginExtraKeysTest {

    private val environment = LinuxEnvironment(
        id = 7,
        distribution = Distribution.Debian,
        runtime = RuntimeKind.PRoot,
        storageBytes = null,
        status = EnvironmentStatus.Stopped,
        osRelease = OsReleaseInfo("debian"),
    )

    private fun text(value: String) = LocalizedText(mapOf("en" to value))

    private fun plugin(enabled: Boolean = true, scope: Set<Long>? = null) = InstalledPlugin(
        manifest = PluginManifest(
            id = "dev.example.keys",
            version = "1.0.0",
            minAppVersion = 1,
            name = text("Keys"),
            summary = text(""),
            description = text(""),
            developer = "dev",
            license = "MIT",
            sourceUrl = "https://example.com",
            environments = null,
            capabilities = emptySet(),
            requires = PluginRequires(),
            contributions = PluginContributions(
                extraKeyAdditions = listOf(
                    ExtraKeyAdditionContribution(
                        id = "ops",
                        name = text("Ops"),
                        keys = listOf(
                            ExtraKeySpec.Text("ls"),
                            ExtraKeySpec.Script("scripts/op.sh", text("Run"), null),
                            ExtraKeySpec.Page("dash", text("Dash"), null),
                            ExtraKeySpec.Page("missing", text("Gone"), null),
                        ),
                    ),
                ),
                pages = listOf(PageContribution("dash", text("Dash"), "pages/dash.json", "scripts/dash.sh")),
            ),
        ),
        previousVersion = null,
        enabled = enabled,
        environments = scope,
    )

    private fun shown(plugin: InstalledPlugin, scripts: Boolean) =
        listOf(plugin).extraKeysFor(environment, null, scripts).map { it.spec }

    @Test
    fun anEnabledPluginAppendsEveryKeyInManifestOrder() {
        val keys = listOf(plugin()).extraKeysFor(environment, null, scripts = true)
        assertEquals(listOf(0, 1, 2), keys.map { it.index })
        assertTrue(keys[0].spec is ExtraKeySpec.Text)
        assertTrue(keys[1].spec is ExtraKeySpec.Script)
        assertTrue(keys[2].target is PluginUiTarget.Page)
    }

    @Test
    fun anEnvironmentThatCannotHostScriptsKeepsOnlyTheTextKeys() {
        assertEquals(listOf(ExtraKeySpec.Text("ls")), shown(plugin(), scripts = false))
    }

    @Test
    fun aDisabledPluginAppendsNothing() {
        assertTrue(shown(plugin(enabled = false), scripts = true).isEmpty())
    }

    @Test
    fun aPluginScopedToOtherEnvironmentsAppendsNothing() {
        assertTrue(shown(plugin(scope = setOf(9L)), scripts = true).isEmpty())
    }
}
