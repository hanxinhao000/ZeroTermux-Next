package dev.zerotermux.terminal.data

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RootfsSource
import dev.zerotermux.environment.RuntimeKind
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The `user@host` the mock shell's prompt shows per environment: the fixed values the
 * prototype picked for each distribution, with "other" images named by their catalog entry.
 */
class MockShellIdentityTest {

    private fun environment(
        distribution: Distribution,
        rootfs: RootfsSource? = null,
    ) = LinuxEnvironment(
        id = 1,
        distribution = distribution,
        runtime = RuntimeKind.PRoot,
        storage = "1 GB",
        status = EnvironmentStatus.Stopped,
        rootfs = rootfs,
    )

    private fun rootfs(distribution: String) = RootfsSource(
        itemId = "img",
        url = "https://example.com/img.tar.xz",
        sha256 = "0".repeat(64),
        size = 1,
        chunkSize = null,
        chunkSha256 = emptyList(),
        format = "rootfs-tar",
        compression = "xz",
        distribution = distribution,
        release = "1",
        installedSize = 1,
    )

    @Test
    fun namedDistributionsUseTheirFixedIdentity() {
        assertEquals("u0_a312" to "localhost", mockShellIdentity(environment(Distribution.Termux)))
        assertEquals("dev" to "debian", mockShellIdentity(environment(Distribution.Debian)))
        assertEquals("dev" to "ubuntu", mockShellIdentity(environment(Distribution.Ubuntu)))
        assertEquals("root" to "alpine", mockShellIdentity(environment(Distribution.Alpine)))
    }

    @Test
    fun otherImagesTakeTheCatalogDistributionName() {
        assertEquals("dev" to "devuan", mockShellIdentity(environment(Distribution.Other, rootfs("devuan"))))
    }

    @Test
    fun otherWithoutACatalogEntryReadsLinux() {
        assertEquals("dev" to "linux", mockShellIdentity(environment(Distribution.Other)))
    }
}
