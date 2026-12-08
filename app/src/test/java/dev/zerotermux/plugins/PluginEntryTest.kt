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
        id: String = "dev.example.test",
        version: String = "2.0.0",
        dataOnly: Boolean = false,
        worksIn: List<Distribution>? = null,
        runtimes: Set<RuntimeKind>? = null,
    ) = PluginEntry(
        id = id,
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

    private fun install(
        version: String = "1.0.0",
        environments: Set<Long>? = null,
    ) = PluginInstall(version, enabled = true, environments = environments)

    private fun environment(
        runtime: RuntimeKind,
        id: Long = 1,
        distribution: Distribution = Distribution.Debian,
    ) = LinuxEnvironment(
        id = id,
        distribution = distribution,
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

    @Test
    fun applicableEnvironmentIdsListsOnlyCoveredEnvironments() {
        val ubuntuOnly = entry(worksIn = listOf(Distribution.Ubuntu))
        val environments = listOf(
            environment(RuntimeKind.PRoot, id = 1, distribution = Distribution.Ubuntu),
            environment(RuntimeKind.PRoot, id = 2, distribution = Distribution.Debian),
            // chroot cannot host the scripted plugin, so it is not applicable either.
            environment(RuntimeKind.Chroot, id = 3, distribution = Distribution.Ubuntu),
        )
        assertEquals(setOf(1L), ubuntuOnly.applicableEnvironmentIds(environments))
        assertEquals(setOf(1L, 2L), entry().applicableEnvironmentIds(environments.take(2)))
    }

    @Test
    fun installScopeOnlyAdmitsListedEnvironments() {
        val scoped = install(environments = setOf(1L, 2L))
        assertTrue(scoped.appliesTo(environment(RuntimeKind.PRoot, id = 1)))
        assertFalse(scoped.appliesTo(environment(RuntimeKind.PRoot, id = 3)))
        assertTrue(install().appliesTo(environment(RuntimeKind.PRoot, id = 99)))
    }

    @Test
    fun detailsPageListsOnlyInstalledPluginsCoveringTheEnvironment() {
        val everywhere = entry(id = "dev.example.all")
        val ubuntuOnly = entry(id = "dev.example.ubuntu", worksIn = listOf(Distribution.Ubuntu))
        val scoped = entry(id = "dev.example.scoped")
        val entries = listOf(everywhere, ubuntuOnly, scoped, entry(id = "dev.example.absent"))
        val installed = mapOf(
            "dev.example.all" to install(),
            "dev.example.ubuntu" to install(environments = setOf(7L)),
            "dev.example.scoped" to install(environments = setOf(1L, 7L)),
        )

        // On Debian id=1: "all" applies with no scope; "ubuntu" fails worksIn;
        // "scoped" applies and its scope names this environment; "absent" is not installed.
        val debian = environment(RuntimeKind.PRoot, id = 1)
        assertEquals(
            listOf("dev.example.all", "dev.example.scoped"),
            pluginsInstalledFor(entries, installed, debian).map { it.first.id },
        )

        // On Ubuntu id=7 every installed entry covers it: worksIn passes for "ubuntu" and
        // its scope names 7; "scoped" names 7 too.
        val ubuntu = environment(RuntimeKind.PRoot, id = 7, distribution = Distribution.Ubuntu)
        assertEquals(
            listOf("dev.example.all", "dev.example.ubuntu", "dev.example.scoped"),
            pluginsInstalledFor(entries, installed, ubuntu).map { it.first.id },
        )

        // The pairs carry the install state the page edits.
        val pairs = pluginsInstalledFor(entries, installed, debian)
        assertEquals(installed.getValue("dev.example.all"), pairs[0].second)
    }
}
