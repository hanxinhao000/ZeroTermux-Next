package dev.zerotermux.app

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.OsReleaseInfo
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.defaultProfileId
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PluginChange
import dev.zerotermux.plugins.PluginContributions
import dev.zerotermux.plugins.PluginEnvironmentChange
import dev.zerotermux.plugins.PluginEnvironmentPlan
import dev.zerotermux.plugins.PluginEnvironmentPlanResult
import dev.zerotermux.plugins.PluginManifest
import dev.zerotermux.plugins.PluginNewProfile
import dev.zerotermux.plugins.PluginRequires
import dev.zerotermux.plugins.PluginShellChange
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The `environment` response from check to write: who may ask, what the person is shown
 * (every changed setting with its value before and after), and what a confirmed plan writes.
 * A cancelled plan never reaches the writer, so nothing here covers it beyond the plan itself
 * carrying no side effects.
 */
class PluginEnvironmentPlannerTest {

    private fun environment(
        runtime: RuntimeKind = RuntimeKind.PRoot,
        customName: String? = null,
        profileId: String? = null,
    ) = LinuxEnvironment(
        id = 7,
        distribution = Distribution.Debian,
        runtime = runtime,
        storageBytes = null,
        status = EnvironmentStatus.Stopped,
        customName = customName,
        profileId = profileId,
        osRelease = OsReleaseInfo("debian"),
    )

    private fun plugin(
        enabled: Boolean = true,
        modifyEnvironment: Boolean = true,
        scope: Set<Long>? = null,
    ) = InstalledPlugin(
        manifest = PluginManifest(
            id = "dev.example.tools",
            version = "1.0.0",
            minAppVersion = 1,
            name = LocalizedText(mapOf("en" to "Tools")),
            summary = LocalizedText(mapOf("en" to "")),
            description = LocalizedText(mapOf("en" to "")),
            developer = "dev",
            license = "MIT",
            sourceUrl = "https://example.com",
            environments = null,
            capabilities = emptySet(),
            modifyEnvironment = modifyEnvironment,
            requires = PluginRequires(),
            contributions = PluginContributions(),
        ),
        previousVersion = null,
        enabled = enabled,
        environments = scope,
    )

    private val defaultProfile = RuntimeProfile(defaultProfileId(RuntimeKind.PRoot), RuntimeKind.PRoot, null)
    private val customProfile = RuntimeProfile("mine", RuntimeKind.PRoot, "Mine", fakeRoot = false)
    private val chrootProfile = RuntimeProfile("chroot-one", RuntimeKind.Chroot, "Chroot one")
    private val profiles = listOf(defaultProfile, customProfile, chrootProfile)

    private fun plan(
        change: PluginEnvironmentChange,
        plugin: InstalledPlugin = plugin(),
        environment: LinuxEnvironment = environment(),
        currentShell: String? = "/bin/bash",
        shells: List<String>? = listOf("/bin/bash", "/bin/zsh"),
    ) = planPluginEnvironmentChange(
        plugin, "Tools", environment, change, profiles, { "new-id" }, currentShell, shells,
    )

    private fun ready(result: PluginEnvironmentPlanResult) =
        (result as PluginEnvironmentPlanResult.Ready).plan

    private fun invalid(result: PluginEnvironmentPlanResult) =
        (result as PluginEnvironmentPlanResult.Invalid).reason

    @Test
    fun aPluginWithoutTheCapabilityIsRefusedBeforeAnythingIsShown() {
        val result = plan(PluginEnvironmentChange(name = "x"), plugin = plugin(modifyEnvironment = false))
        assertEquals("plugin lacks the modify-environment capability", invalid(result))
    }

    @Test
    fun aDisabledPluginAndOneScopedElsewhereAreRefused() {
        val change = PluginEnvironmentChange(name = "x")
        assertEquals("plugin is disabled", invalid(plan(change, plugin = plugin(enabled = false))))
        assertEquals(
            "plugin does not apply to environment 7",
            invalid(plan(change, plugin = plugin(scope = setOf(9L)))),
        )
    }

    @Test
    fun renameShowsTheNameBeforeAndAfter() {
        val shown = ready(plan(PluginEnvironmentChange(name = "  My Debian "), environment = environment(customName = "Old")))
        assertEquals(PluginChange("Old", "My Debian"), shown.name)
        assertNull(shown.profile)
        assertNull(shown.loginShell)
    }

    @Test
    fun aBlankNameClearsTheCustomNameAndTheSameNameChangesNothing() {
        val cleared = ready(plan(PluginEnvironmentChange(name = ""), environment = environment(customName = "Old")))
        assertEquals(PluginChange<String?>("Old", null), cleared.name)
        val same = ready(plan(PluginEnvironmentChange(name = "Old"), environment = environment(customName = "Old")))
        assertTrue(same.isEmpty)
    }

    @Test
    fun switchingToAnExistingConfigurationShowsBothConfigurations() {
        val shown = ready(plan(PluginEnvironmentChange(profile = "mine")))
        assertEquals(PluginChange(defaultProfile, customProfile), shown.profile)
        assertFalse(shown.createsProfile)
        // Asking for the configuration already in use changes nothing.
        assertTrue(ready(plan(PluginEnvironmentChange(profile = defaultProfile.id))).isEmpty)
    }

    @Test
    fun aConfigurationThatDoesNotExistOrBelongsToAnotherRuntimeInvalidatesTheResponse() {
        assertTrue(invalid(plan(PluginEnvironmentChange(profile = "ghost"))).contains("ghost"))
        assertTrue(invalid(plan(PluginEnvironmentChange(profile = "chroot-one"))).contains("chroot-one"))
        val termux = environment(runtime = RuntimeKind.Termux)
        assertTrue(invalid(plan(PluginEnvironmentChange(profile = "mine"), environment = termux)).contains("Termux"))
    }

    @Test
    fun aNewConfigurationIsPlannedWithTheEnvironmentsRuntimeAndCountsItsSettings() {
        val shown = ready(
            plan(
                PluginEnvironmentChange(
                    newProfile = PluginNewProfile(sharedStorage = false, hostname = "box", memoryLimitMb = 512),
                ),
            ),
        )
        assertTrue(shown.createsProfile)
        assertEquals(3, shown.newProfileSettings)
        val created = shown.profile!!.after
        assertEquals("new-id", created.id)
        assertEquals(RuntimeKind.PRoot, created.runtime)
        assertEquals("Tools", created.name)
        assertFalse(created.sharedStorage)
        assertEquals(defaultProfile, shown.profile!!.before)
    }

    @Test
    fun theLoginShellMustBeOneTheRuntimeOffers() {
        val shown = ready(plan(PluginEnvironmentChange(loginShell = "/bin/zsh")))
        assertEquals(PluginShellChange("/bin/bash", "/bin/zsh"), shown.loginShell)
        assertTrue(invalid(plan(PluginEnvironmentChange(loginShell = "/bin/fish"))).contains("/bin/fish"))
        assertEquals(
            "runtime offers no login shell choice",
            invalid(plan(PluginEnvironmentChange(loginShell = "/bin/zsh"), shells = null)),
        )
        assertTrue(ready(plan(PluginEnvironmentChange(loginShell = "/bin/bash"))).isEmpty)
    }

    @Test
    fun everyRequestedPartAppearsInOnePlan() {
        val shown = ready(
            plan(
                PluginEnvironmentChange(name = "New", profile = "mine", loginShell = "/bin/zsh"),
                environment = environment(customName = "Old"),
            ),
        )
        assertEquals(PluginChange<String?>("Old", "New"), shown.name)
        assertEquals(customProfile, shown.profile?.after)
        assertEquals("/bin/zsh", shown.loginShell?.after)
    }

    private class RecordingWriter(
        private val saves: Boolean = true,
        private val shellWrites: Boolean = true,
    ) : PluginEnvironmentWriter {
        val calls = mutableListOf<String>()
        override fun rename(id: Long, name: String) { calls += "rename:$id:$name" }
        override fun clearName(id: Long) { calls += "clearName:$id" }
        override fun saveProfile(profile: RuntimeProfile): Boolean {
            calls += "saveProfile:${profile.id}"
            return saves
        }
        override fun setProfile(id: Long, profileId: String) { calls += "setProfile:$id:$profileId" }
        override suspend fun setLoginShell(id: Long, shell: String): Boolean {
            calls += "setLoginShell:$id:$shell"
            return shellWrites
        }
    }

    @Test
    fun aConfirmedPlanWritesEachPartInOrder() = runBlocking {
        val shown = ready(
            plan(
                PluginEnvironmentChange(
                    name = "New",
                    newProfile = PluginNewProfile(isolate = true),
                    loginShell = "/bin/zsh",
                ),
            ),
        )
        val writer = RecordingWriter()
        assertTrue(writePluginEnvironmentPlan(shown, writer))
        assertEquals(
            listOf("rename:7:New", "saveProfile:new-id", "setProfile:7:new-id", "setLoginShell:7:/bin/zsh"),
            writer.calls,
        )
    }

    @Test
    fun aClearedNameGoesThroughClearName() = runBlocking {
        val shown = ready(plan(PluginEnvironmentChange(name = ""), environment = environment(customName = "Old")))
        val writer = RecordingWriter()
        assertTrue(writePluginEnvironmentPlan(shown, writer))
        assertEquals(listOf("clearName:7"), writer.calls)
    }

    @Test
    fun aNewConfigurationTheStoreRefusesIsNeverSwitchedTo() = runBlocking {
        val shown = ready(plan(PluginEnvironmentChange(newProfile = PluginNewProfile(isolate = true), loginShell = "/bin/zsh")))
        val writer = RecordingWriter(saves = false)
        assertFalse(writePluginEnvironmentPlan(shown, writer))
        assertEquals(listOf("saveProfile:new-id"), writer.calls)
    }

    @Test
    fun aRefusedShellWriteReportsFailure() = runBlocking {
        val shown = ready(plan(PluginEnvironmentChange(loginShell = "/bin/zsh")))
        assertFalse(writePluginEnvironmentPlan(shown, RecordingWriter(shellWrites = false)))
    }

    @Test
    fun anEmptyPlanWritesNothing() = runBlocking {
        val writer = RecordingWriter()
        assertTrue(writePluginEnvironmentPlan(PluginEnvironmentPlan(environment()), writer))
        assertTrue(writer.calls.isEmpty())
    }
}
