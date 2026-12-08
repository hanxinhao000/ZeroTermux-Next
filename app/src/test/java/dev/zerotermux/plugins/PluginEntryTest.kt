package dev.zerotermux.plugins

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The market entry's own rules: an update is only ever an older installed version, and a
 * data-only plugin applies on runtimes that cannot host scripts while a scripted one does not.
 */
class PluginEntryTest {

    private fun entry(
        version: String = "2.0.0",
        dataOnly: Boolean = false,
        worksIn: List<Distribution>? = null,
        runtimes: Set<RuntimeKind>? = null,
    ) = PluginEntry(
        id = "dev.example.test",
        name = LocalizedText("Test", null),
        summary = LocalizedText("Test", null),
        about = LocalizedText("Test", null),
        developer = "tester",
        verified = false,
        version = version,
        installs = null,
        license = "MIT",
        sourceUrl = "https://example.com",
        feedbackUrl = null,
        icon = null,
        worksIn = worksIn,
        runtimes = runtimes,
        uiChanges = emptyList(),
        execChanges = emptyList(),
        whatsNew = null,
        installed = null,
        origin = null,
        sharedBy = null,
        dataOnly = dataOnly,
    )

    private fun install(version: String) = PluginInstall(version, enabled = true)

    private fun environment(runtime: RuntimeKind) = LinuxEnvironment(
        id = 1,
        distribution = Distribution.Debian,
        runtime = runtime,
        storage = "1 GB",
        status = EnvironmentStatus.Stopped,
    )

    @Test
    fun updateIsOnlyAnOlderInstalledVersion() {
        val entry = entry(version = "2.0.0")
        assertTrue(entry.updateAvailable(install("1.9.0")))
        assertFalse(entry.updateAvailable(install("2.0.0")))
        // A package installed from a file can be newer than the catalog; that is not an update.
        assertFalse(entry.updateAvailable(install("2.1.0")))
    }

    @Test
    fun dataOnlyPluginAppliesOnRuntimesWithoutAScriptHost() {
        val chroot = environment(RuntimeKind.Chroot)
        val avf = environment(RuntimeKind.Avf)
        assertTrue(entry(dataOnly = true).appliesTo(chroot))
        assertTrue(entry(dataOnly = true).appliesTo(avf))
        assertFalse(entry(dataOnly = false).appliesTo(chroot))
        assertFalse(entry(dataOnly = false).appliesTo(avf))
        assertTrue(entry(dataOnly = false).appliesTo(environment(RuntimeKind.PRoot)))
    }

    @Test
    fun declaredRuntimesStillNarrowDataOnlyPlugins() {
        val entry = entry(dataOnly = true, runtimes = setOf(RuntimeKind.PRoot))
        assertTrue(entry.appliesTo(environment(RuntimeKind.PRoot)))
        assertFalse(entry.appliesTo(environment(RuntimeKind.ChrootNg)))
        assertFalse(entry.appliesTo(environment(RuntimeKind.Termux)))
    }

    @Test
    fun worksInStillAppliesToDataOnlyPlugins() {
        val entry = entry(dataOnly = true, worksIn = listOf(Distribution.Ubuntu))
        val ubuntu = LinuxEnvironment(
            id = 1,
            distribution = Distribution.Ubuntu,
            runtime = RuntimeKind.Chroot,
            storage = "1 GB",
            status = EnvironmentStatus.Stopped,
        )
        assertTrue(entry.appliesTo(ubuntu))
        assertFalse(entry.appliesTo(environment(RuntimeKind.Chroot)))
    }
}
