package dev.zerotermux.plugins

import dev.zerotermux.plugins.data.ManifestResult
import dev.zerotermux.plugins.data.PluginPackages
import dev.zerotermux.plugins.data.PluginPackages.PackageResult
import dev.zerotermux.plugins.data.PluginPages
import dev.zerotermux.plugins.data.parsePluginManifest
import dev.zerotermux.plugins.host.HostCapability
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipFile

/**
 * Pins the regression fixtures under `plugin-compat/regression`: the packaged `.ztplugin`
 * files must pass the app's own package check, every one of the 17 contribution kinds must
 * come out of the manifest parser, and the packages must match their source directories so
 * a forgotten repack fails here. Golden outputs for these packages belong to the
 * compatibility test, not to this class.
 */
class PluginRegressionFixtureTest {

    private val appVersion = 99

    private val root: File = File(
        checkNotNull(javaClass.classLoader?.getResource("plugin-compat/regression")) {
            "plugin-compat/regression is missing from the test resources"
        }.toURI(),
    )

    private fun inspect(packageName: String): PluginManifest {
        val result = PluginPackages.inspect(File(root, packageName)) { parsePluginManifest(it, appVersion) }
        assertTrue("$packageName was rejected: $result", result is PackageResult.Success)
        return (result as PackageResult.Success).manifest
    }

    private fun everything(): PluginManifest = inspect("dev.zerotermux.test.everything-1.0.0.ztplugin")

    @Test
    fun bothPackagesPassTheAppPackageCheck() {
        assertEquals("dev.zerotermux.test.everything", everything().id)
        assertEquals("dev.zerotermux.test.dependency", inspect("dev.zerotermux.test.dependency-1.0.0.ztplugin").id)
    }

    @Test
    fun everyContributionKindIsParsed() {
        val c = everything().contributions
        assertEquals(setOf("static-scheme", "script-scheme"), c.colorSchemes.map { it.id }.toSet())
        assertNotNull(c.colorSchemes.single { it.id == "static-scheme" }.file)
        assertNotNull(c.colorSchemes.single { it.id == "script-scheme" }.script)
        assertEquals(setOf("static-keys", "script-keys"), c.extraKeys.map { it.id }.toSet())
        assertNotNull(c.extraKeys.single { it.id == "static-keys" }.file)
        assertNotNull(c.extraKeys.single { it.id == "script-keys" }.script)

        val keys = c.extraKeyAdditions.single().keys
        assertTrue(keys.any { it is ExtraKeySpec.Text })
        assertTrue(keys.any { it is ExtraKeySpec.Script })
        assertTrue(keys.any { it is ExtraKeySpec.Page })

        val terminal = c.terminalActions
        assertTrue(terminal.any { it.kind == TerminalActionKind.Toggle })
        assertTrue(terminal.any { it.script != null && it.run == PluginRunMode.Background })
        assertTrue(terminal.any { it.script != null && it.run == PluginRunMode.Session })
        assertTrue(terminal.any { it.panel != null })
        assertTrue(c.environmentActions.any { it.script != null })
        assertTrue(c.environmentActions.any { it.panel != null })

        assertEquals(2, c.panels.size)
        assertEquals(2, c.pages.size)
        assertEquals(1, c.infoRows.size)
        assertEquals(1, c.runtimes.size)
        assertEquals(1, c.backgroundTasks.size)
        assertEquals(1, c.services.size)
        assertEquals(
            setOf(McpToolPermission.Read, McpToolPermission.Operate, McpToolPermission.Delete),
            c.mcpTools.map { it.permission }.toSet(),
        )
        assertEquals(PluginHookEvent.entries.toSet(), c.hooks.keys)
        assertEquals(2, c.shortcuts.size)
        assertEquals(1, c.onBoot.size)
        assertEquals(1, c.secrets.size)
        assertNotNull(c.terminalStatus)
    }

    @Test
    fun topLevelFieldsAndCapabilitiesAreAllDeclared() {
        val manifest = everything()
        assertEquals("dashboard", manifest.settings)
        assertEquals(listOf("dev.zerotermux.test.dependency"), manifest.dependencies.map { it.pluginId })
        assertEquals(listOf("ping"), manifest.exports.map { it.id })
        assertEquals(listOf("sh"), manifest.requires.commands.map { it.name })
        assertEquals(PluginCapability.entries.toSet(), manifest.capabilities)
        assertTrue(manifest.modifyEnvironment)
        assertEquals(HostCapability.entries.toSet(), manifest.hostCapabilities)
        assertEquals("icon.svg", manifest.icon)
    }

    @Test
    fun dependencyPackageExportsTheOperationTheDependentCalls() {
        val dependency = inspect("dev.zerotermux.test.dependency-1.0.0.ztplugin")
        assertEquals(listOf("echo"), dependency.exports.map { it.id })
    }

    @Test
    fun dashboardPageUsesAllThirteenComponents() {
        val manifest = everything()
        val page = manifest.contributions.pages.single { it.id == "dashboard" }
        val json = ZipFile(File(root, "dev.zerotermux.test.everything-1.0.0.ztplugin")).use { zip ->
            zip.getInputStream(zip.getEntry(page.file)).bufferedReader().readText()
        }
        val targets = (manifest.contributions.pages.map { it.id } + manifest.contributions.panels.map { it.id }).toSet()
        val parsed = PluginPages.parse(json, targets)
        assertTrue("dashboard page rejected: $parsed", parsed is PluginPages.PageResult.Success)
        val kinds = (parsed as PluginPages.PageResult.Success).page.components.map { it::class }.toSet()
        assertEquals(13, kinds.size)
    }

    @Test
    fun packagesMatchTheirSourceDirectories() {
        for ((source, packageName) in listOf(
            "everything" to "dev.zerotermux.test.everything-1.0.0.ztplugin",
            "dependency" to "dev.zerotermux.test.dependency-1.0.0.ztplugin",
        )) {
            val sourceDir = File(root, source)
            val expected = sourceDir.walkTopDown().filter { it.isFile }
                .associate { it.relativeTo(sourceDir).invariantSeparatorsPath to it.readBytes().toList() }
            val actual = ZipFile(File(root, packageName)).use { zip ->
                zip.entries().asSequence().filterNot { it.isDirectory }
                    .associate { it.name to zip.getInputStream(it).readBytes().toList() }
            }
            assertEquals("$packageName is stale; repack it with pack.py", expected, actual)
        }
    }
}
