package dev.zerotermux.environment.data

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DefaultTermuxEnvironmentTest {

    private fun env(id: Long, used: Long?, runtime: RuntimeKind = RuntimeKind.Termux) = LinuxEnvironment(
        id = id,
        distribution = if (runtime == RuntimeKind.Termux) Distribution.Termux else Distribution.Debian,
        runtime = runtime,
        status = EnvironmentStatus.Stopped,
        lastUsedAt = used,
    )

    @Test
    fun `the default environment is the installed Termux one used most recently`() {
        val records = listOf(env(1, 10), env(2, 30), env(3, 20), env(4, 99, RuntimeKind.PRoot))
        assertEquals(2L, defaultTermuxEnvironment(records) { true }?.id)
        assertEquals(3L, defaultTermuxEnvironment(records) { it != 2L }?.id)
    }

    @Test
    fun `ties and never used environments fall to the earliest created`() {
        assertEquals(1L, defaultTermuxEnvironment(listOf(env(2, null), env(1, null))) { true }?.id)
        assertEquals(1L, defaultTermuxEnvironment(listOf(env(2, 5), env(1, 5))) { true }?.id)
        assertEquals(2L, defaultTermuxEnvironment(listOf(env(2, 1), env(1, null))) { true }?.id)
    }

    @Test
    fun `no installed Termux environment gives none`() {
        assertNull(defaultTermuxEnvironment(emptyList()) { true })
        assertNull(defaultTermuxEnvironment(listOf(env(1, 1))) { false })
        assertNull(defaultTermuxEnvironment(listOf(env(1, 1, RuntimeKind.PRoot))) { true })
    }
}
