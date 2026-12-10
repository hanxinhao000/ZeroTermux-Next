package dev.zerotermux.plugins

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.OsReleaseInfo
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.defaultProfileId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The `environments`/`requires` judgement every script contribution shares:
 * os-release word matching, the root rule per runtime and the package-manager
 * keys `requires.commands` resolves against.
 */
class PluginRequiresTest {

    private fun env(
        distribution: Distribution = Distribution.Debian,
        runtime: RuntimeKind = RuntimeKind.PRoot,
        osRelease: OsReleaseInfo? = OsReleaseInfo("debian", emptyList(), "12"),
    ) = LinuxEnvironment(
        id = 1,
        distribution = distribution,
        runtime = runtime,
        storage = "1 GB",
        status = EnvironmentStatus.Stopped,
        osRelease = osRelease,
    )

    private fun manifest(
        environments: Set<String>? = null,
        requires: PluginRequires = PluginRequires(),
    ) = PluginManifest(
        id = "dev.example.test",
        version = "1.0.0",
        minAppVersion = 1,
        name = LocalizedText(mapOf("en" to "t")),
        summary = LocalizedText(mapOf("en" to "")),
        description = LocalizedText(mapOf("en" to "")),
        developer = "dev",
        license = "MIT",
        sourceUrl = "https://example.com",
        environments = environments,
        capabilities = emptySet(),
        requires = requires,
        contributions = PluginContributions(),
    )

    @Test
    fun environmentWordsMatchIdAndIdLike() {
        val ubuntu = env(
            distribution = Distribution.Ubuntu,
            osRelease = OsReleaseInfo("ubuntu", listOf("debian"), "24.04"),
        )
        // "debian" reaches Ubuntu through ID_LIKE; "ubuntu" through ID itself.
        assertTrue(environmentsMatch(setOf("debian"), ubuntu))
        assertTrue(environmentsMatch(setOf("ubuntu"), ubuntu))
        assertFalse(environmentsMatch(setOf("fedora"), ubuntu))
        // An unreadable os-release matches no word.
        assertFalse(environmentsMatch(setOf("debian"), env(osRelease = null)))
        assertFalse(environmentsMatch(setOf("debian"), env(osRelease = OsReleaseInfo.EMPTY)))
        // The literal termux word is just the Termux identity's ID.
        assertTrue(environmentsMatch(setOf("termux"), env(osRelease = OsReleaseInfo.TERMUX)))
        assertFalse(environmentsMatch(setOf("termux"), env()))
    }

    @Test
    fun scriptsApplyChecksEnvironmentsRootAndCommandKeys() {
        val debian = env()
        assertTrue(manifest().scriptsApplyTo(debian, root = true))
        assertFalse(manifest(environments = setOf("fedora")).scriptsApplyTo(debian, root = true))
        assertTrue(manifest(environments = setOf("debian")).scriptsApplyTo(debian, root = true))

        val needsRoot = manifest(requires = PluginRequires(root = true))
        assertTrue(needsRoot.scriptsApplyTo(debian, root = true))
        assertFalse(needsRoot.scriptsApplyTo(debian, root = false))

        // Every declared command must name the environment's package manager.
        val curl = RequiredCommand("curl", mapOf("apt" to "curl", "apk" to "curl"))
        val needsCurl = manifest(requires = PluginRequires(commands = listOf(curl)))
        assertTrue(needsCurl.scriptsApplyTo(debian, root = true))
        // Alpine's manager is apk: covered. Arch's pacman is not declared: not covered.
        assertTrue(
            needsCurl.scriptsApplyTo(
                env(distribution = Distribution.Alpine, osRelease = OsReleaseInfo("alpine")),
                root = true,
            ),
        )
        assertFalse(
            needsCurl.scriptsApplyTo(
                env(distribution = Distribution.Arch, osRelease = OsReleaseInfo("arch")),
                root = true,
            ),
        )
        // Other has no package manager at all.
        assertFalse(
            needsCurl.scriptsApplyTo(
                env(distribution = Distribution.Other, osRelease = OsReleaseInfo("plan9")),
                root = true,
            ),
        )
    }

    @Test
    fun scriptRunsAsRootFollowsRuntimeAndProfile() {
        // PRoot fakes root by default; the profile can turn it off.
        assertTrue(scriptRunsAsRoot(RuntimeKind.PRoot, null))
        assertFalse(
            scriptRunsAsRoot(
                RuntimeKind.PRoot,
                RuntimeProfile(defaultProfileId(RuntimeKind.PRoot), RuntimeKind.PRoot, name = null, fakeRoot = false),
            ),
        )
        assertTrue(scriptRunsAsRoot(RuntimeKind.Chroot, null))
        assertTrue(scriptRunsAsRoot(RuntimeKind.Plugin, null))
        assertFalse(scriptRunsAsRoot(RuntimeKind.ChrootNg, null))
        assertFalse(scriptRunsAsRoot(RuntimeKind.Termux, null))
    }

    @Test
    fun requirementPlanResolvesPackagesPerManager() {
        val commands = listOf(
            RequiredCommand("curl", mapOf("apt" to "curl", "apk" to "curl", "xbps" to "curl")),
            RequiredCommand("rsync", mapOf("apt" to "rsync")),
        )
        val plan = manifest(requires = PluginRequires(commands = commands))
            .requirementPlan(env())
        assertEquals(
            listOf(
                RequiredCommandPlan("curl", "curl", "sudo apt install -y curl"),
                RequiredCommandPlan("rsync", "rsync", "sudo apt install -y rsync"),
            ),
            plan,
        )

        // Void's manager is xbps-install: the xbps key resolves, apt-only rsync does not.
        val void = planOf(manifest(requires = PluginRequires(commands = commands)), Distribution.Void)
        assertEquals("sudo xbps-install -S -y curl", void[0].installCommand)
        assertNull(void[1].packageName)
        assertNull(void[1].installCommand)

        // No package manager: names still listed, packages and commands absent.
        val other = planOf(manifest(requires = PluginRequires(commands = commands)), Distribution.Other)
        assertEquals(listOf("curl", "rsync"), other.map { it.name })
        assertTrue(other.all { it.packageName == null && it.installCommand == null })
    }

    private fun planOf(manifest: PluginManifest, distribution: Distribution) =
        manifest.requirementPlan(
            env(distribution = distribution, osRelease = OsReleaseInfo(distribution.pluginOsWord ?: "x")),
        )
}
