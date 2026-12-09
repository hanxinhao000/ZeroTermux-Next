package dev.zerotermux.ssh.data

import dev.zerotermux.ssh.SshAuthMethod
import dev.zerotermux.ssh.SshAuthentication
import dev.zerotermux.ssh.SshHostDraft
import dev.zerotermux.terminal.TerminalTransport
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SshBackends.delete] routes by host id and cleans the sign-in state aimed at the host:
 * the example backend and the real one are exercised side by side, sessions come from
 * [SshSessionHost] over a scripted `connect`.
 */
class SshBackendsTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    private class MemoryStorage : KeyValueStorage {
        private val values = mutableMapOf<String, String>()
        override fun getString(key: String): String? = values[key]
        override fun putString(key: String, value: String) {
            values[key] = value
        }
        override fun remove(key: String) {
            values.remove(key)
        }
    }

    private class MemorySealer : PrivateKeySealer {
        override fun seal(plain: ByteArray): ByteArray = plain.copyOf()
        override fun open(sealed: ByteArray): ByteArray = sealed.copyOf()
    }

    private class FakeSession : SshClientSession {
        private val dropped = MutableSharedFlow<Throwable?>(replay = 1, extraBufferCapacity = 8)
        override val disconnected: Flow<Throwable?> = dropped
        val disconnects = AtomicInteger()

        override suspend fun openTerminal(columns: Int, rows: Int): TerminalTransport =
            FakeTransport()

        override suspend fun readOsRelease() = null

        override suspend fun openSftp(): SshFileStore = throw UnsupportedOperationException()

        override suspend fun disconnect() {
            disconnects.incrementAndGet()
        }
    }

    private class FakeTransport : TerminalTransport {
        private val _exitStatus = MutableStateFlow<Int?>(null)
        override val exitStatus: StateFlow<Int?> = _exitStatus
        private val _output = MutableSharedFlow<ByteArray>(extraBufferCapacity = 8)
        override val output: Flow<ByteArray> = _output

        override suspend fun write(bytes: ByteArray) = Unit
        override fun resize(columns: Int, rows: Int) = Unit
        override fun close() = Unit
    }

    private inner class Fixture {
        val mock = MockSshBackend(showExamples = true, scope)
        val hostStore = SshHostStore(MemoryStorage(), MemoryStorage())
        val keyStore = SshKeyStore(MemoryStorage(), MemorySealer(), showExamples = false)
        val sessions = SshSessionHost(startService = {}, connect = { _, _ -> FakeSession() })
        val real = RealSshBackend(hostStore, keyStore, sessions, scope)
        val backends = SshBackends(mock, real, scope)
    }

    private fun draft(name: String, address: String, port: Int = 22) = SshHostDraft(
        name = name,
        address = address,
        username = "user",
        port = port,
        authentication = SshAuthentication(SshAuthMethod.Password),
    )

    private suspend fun awaitTrue(timeoutMs: Long = 20_000, ready: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!ready()) delay(25)
        }
    }

    @Test(timeout = 30_000)
    fun `delete removes an example host and its session`() = runBlocking {
        val f = Fixture()
        // example-nas owns the mock's only session.
        val exampleId = "example-nas"
        awaitTrue { f.backends.snapshot.value.sessions.any { it.hostId == exampleId } }

        f.backends.delete(exampleId)

        awaitTrue {
            val state = f.backends.snapshot.value
            state.hosts.none { it.id == exampleId } &&
                state.hosts.any { it.id.startsWith(RealSshBackend.EXAMPLE_PREFIX) } &&
                state.sessions.none { it.hostId == exampleId }
        }
    }

    @Test(timeout = 30_000)
    fun `delete removes a real host from the snapshot`() = runBlocking {
        val f = Fixture()
        f.real.save(null, draft("nas", "nas.local"))
        val hostId = f.hostStore.hosts.value.single().id

        f.backends.delete(hostId)

        awaitTrue { f.backends.snapshot.value.hosts.none { it.id == hostId } }
        assertTrue(f.hostStore.hosts.value.isEmpty())
    }

    @Test(timeout = 30_000)
    fun `delete cancels the sign-in attempt open on the host`() = runBlocking {
        val f = Fixture()
        // Nothing listens on port 1, so the attempt can only end in failure — but it must
        // stay the running flow until delete ends it.
        f.real.save(null, draft("localhost", "127.0.0.1", port = 1))
        val host = f.hostStore.hosts.value.single()
        f.backends.beginAuth(host, null)
        assertTrue(f.backends.authFlow.value != null)

        f.backends.delete(host.id)

        assertNull(f.backends.authFlow.value)
    }

    @Test(timeout = 30_000)
    fun `delete forgets a pending re-auth for the host`() = runBlocking {
        val f = Fixture()
        f.real.save(null, draft("nas", "nas.local"))
        val host = f.hostStore.hosts.value.single()
        val sessionId = f.sessions.adopt(host, FakeSession(), null, f.keyStore)
        // The session host reports an auth failure the way it does on a dropped link.
        f.sessions.onAuthNeeded(sessionId)
        awaitTrue { f.backends.reauthRequest.value?.hostId == host.id }

        f.backends.delete(host.id)

        assertNull(f.backends.reauthRequest.value)
        assertTrue(f.sessions.records.value.isEmpty())
    }
}
