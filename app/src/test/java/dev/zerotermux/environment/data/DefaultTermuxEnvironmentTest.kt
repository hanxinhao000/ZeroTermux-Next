package dev.zerotermux.environment.data

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DefaultTermuxEnvironmentTest {

    private fun environment(id: Long, runtime: RuntimeKind, lastUsedAt: Long?) = LinuxEnvironment(
        id = id,
        distribution = if (runtime == RuntimeKind.Termux) Distribution.Termux else Distribution.Debian,
        runtime = runtime,
        status = EnvironmentStatus.Stopped,
        lastUsedAt = lastUsedAt,
    )

    @Test
    fun theTermuxEnvironmentUsedMostRecentlyIsTheDefault() {
        val environments = listOf(
            environment(1, RuntimeKind.Termux, lastUsedAt = 100),
            environment(2, RuntimeKind.Termux, lastUsedAt = 300),
            environment(3, RuntimeKind.Termux, lastUsedAt = 200),
        )
        assertEquals(2L, defaultTermuxEnvironment(environments)?.id)
    }

    @Test
    fun otherRuntimesNeverBecomeTheDefault() {
        val environments = listOf(
            environment(1, RuntimeKind.PRoot, lastUsedAt = 900),
            environment(2, RuntimeKind.Termux, lastUsedAt = 100),
        )
        assertEquals(2L, defaultTermuxEnvironment(environments)?.id)
    }

    @Test
    fun anEnvironmentNeverUsedIsNotTheDefault() {
        val environments = listOf(environment(1, RuntimeKind.Termux, lastUsedAt = null))
        assertNull(defaultTermuxEnvironment(environments))
    }

    @Test
    fun noEnvironmentsMeansNoDefault() {
        assertNull(defaultTermuxEnvironment(emptyList()))
    }
}
