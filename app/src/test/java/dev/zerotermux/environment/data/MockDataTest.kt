package dev.zerotermux.environment.data

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentSnapshot
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.PluginRuntimeRef
import dev.zerotermux.environment.RootfsSource
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.TerminalSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** In-memory [FlagStore] for the master switch. */
private class MemoryFlags : FlagStore {
    private val values = mutableMapOf<String, Boolean>()
    override fun get(key: String): Boolean = values[key] ?: false
    override fun put(key: String, value: Boolean) {
        values[key] = value
    }
}

private fun stubSession(id: Long, environmentId: Long) =
    TerminalSession(id, environmentId, number = 1, directory = "~", lastCommand = null, lastActiveAt = 0)

private fun stubEnvironment(id: Long) = LinuxEnvironment(
    id = id,
    distribution = Distribution.Debian,
    runtime = RuntimeKind.PRoot,
    storage = "1 GB",
    status = dev.zerotermux.environment.EnvironmentStatus.Stopped,
)

/** An [EnvironmentBackend] that only records which side received each call. */
private class StubBackend(val tag: String) : EnvironmentBackend {
    val snapshotFlow = MutableStateFlow(
        EnvironmentSnapshot(listOf(stubEnvironment(if (tag == "mock") 1 else 4)), emptyList(), false),
    )
    override val snapshot = snapshotFlow
    override val pluginServices = null
    val calls = mutableListOf<String>()
    override suspend fun start(id: Long) { calls += "start:$id" }
    override fun stop(id: Long) { calls += "stop:$id" }
    override fun repair(id: Long) { calls += "repair:$id" }
    override fun openSession(id: Long): Long? { calls += "open:$id"; return null }
    override fun newSession(id: Long, title: String?): Long? { calls += "new:$id"; return null }
    override fun closeSession(sessionId: Long) { calls += "close:$sessionId" }
    override fun touchSession(sessionId: Long) { calls += "touch:$sessionId" }
    override fun createEnvironment(
        distribution: Distribution, name: String, runtime: RuntimeKind,
        declaredRuntimes: Set<RuntimeKind>?, profileId: String?, rootfs: RootfsSource?,
        pluginRuntime: PluginRuntimeRef?,
    ): Long { calls += "create"; return 9 }
    override fun addTermuxEnvironment(): Long { calls += "termux"; return 9 }
    override fun resetExamples(showExamples: Boolean) { calls += "examples:$showExamples" }
    override fun rename(id: Long, name: String) { calls += "rename:$id" }
    override fun setRuntime(id: Long, runtime: RuntimeKind): Boolean { calls += "runtime:$id"; return true }
    override fun setProfile(id: Long, profileId: String?) { calls += "profile:$id" }
    override fun forgetProfile(profileId: String) { calls += "forget:$profileId" }
    override suspend fun delete(id: Long): Boolean { calls += "delete:$id"; return true }
    override suspend fun deleteAll(ids: Set<Long>): Boolean { calls += "deleteAll"; return true }
    override suspend fun cancelInstall(id: Long) { calls += "cancel:$id" }
    override fun install(id: Long) { calls += "install:$id" }
    override fun resumeInstalls() { calls += "resume" }
    override suspend fun availableShells(id: Long): List<String>? { calls += "shells:$id"; return null }
    override suspend fun loginShell(id: Long): String? { calls += "loginShell:$id"; return null }
    override suspend fun setLoginShell(id: Long, shell: String): Boolean { calls += "setShell:$id"; return true }
}

class MockDataTest {

    @Test
    fun `switch defaults off and persists`() {
        val store = MemoryFlags()
        val settings = MockDataSettings(store, allowed = true)
        assertFalse(settings.enabled.value)
        settings.setEnabled(true)
        assertTrue(settings.enabled.value)
        // A new instance on the same store sees the persisted choice.
        assertTrue(MockDataSettings(store, allowed = true).enabled.value)
    }

    @Test
    fun `release builds ignore a stored on`() {
        val store = MemoryFlags()
        store.put("mock_data", true)
        val settings = MockDataSettings(store, allowed = false)
        assertFalse(settings.enabled.value)
        settings.setEnabled(true)
        assertFalse(settings.enabled.value)
        assertTrue(store.get("mock_data"))
    }

    @Test
    fun `facade routes to real by default and mock when on`() = runBlocking {
        val store = MemoryFlags()
        val mockData = MockDataSettings(store, allowed = true)
        val mock = StubBackend("mock")
        val real = StubBackend("real")
        // Unconfined runs the combine eagerly, so the snapshot is current right after each call.
        val backend = SwitchingEnvironmentBackend(
            mockData, mock, real,
            reapSessions = { _, _, _ -> },
            CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )

        assertEquals(listOf(4L), backend.snapshot.value.environments.map { it.id })
        assertFalse(backend.snapshot.value.showExamples)
        backend.stop(4)
        backend.rename(4, "x")
        assertEquals(listOf("stop:4", "rename:4"), real.calls)
        assertTrue(mock.calls.isEmpty())

        backend.resetExamples(true)
        assertTrue(mockData.enabled.value)
        assertEquals(listOf(1L), backend.snapshot.value.environments.map { it.id })
        assertTrue(backend.snapshot.value.showExamples)
        assertEquals(listOf("examples:true"), mock.calls)

        backend.stop(1)
        assertEquals(listOf("examples:true", "stop:1"), mock.calls)
        assertEquals(listOf("stop:4", "rename:4"), real.calls)
    }

    @Test
    fun `switching mock data never shows a session missing from both sides`() {
        val mockData = MockDataSettings(MemoryFlags(), allowed = true)
        val mock = StubBackend("mock")
        val real = StubBackend("real")
        mock.snapshotFlow.value = mock.snapshotFlow.value.copy(terminals = listOf(stubSession(10, 1)))
        real.snapshotFlow.value = real.snapshotFlow.value.copy(terminals = listOf(stubSession(40, 4)))
        val seen = mutableListOf<Set<Long>>()
        // Unconfined runs every flow inline, so each intermediate state of a switch reaches
        // the reaper: two separately updated flows would show the new active side with the
        // old dormant one for a moment.
        val backend = SwitchingEnvironmentBackend(
            mockData, mock, real,
            reapSessions = { active, _, keep -> seen += active.mapTo(HashSet()) { it.id } + keep },
            CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )

        backend.resetExamples(true)
        backend.resetExamples(false)

        assertTrue(seen.size >= 3)
        seen.forEach { assertEquals(setOf(10L, 40L), it) }
    }
}
