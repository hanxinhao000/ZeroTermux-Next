package dev.zerotermux.ssh.data

import dev.zerotermux.ssh.HostKey
import dev.zerotermux.ssh.SshAuthMethod
import dev.zerotermux.ssh.SshAuthentication
import dev.zerotermux.ssh.SshConnectCallbacks
import dev.zerotermux.ssh.SshConnection
import dev.zerotermux.ssh.SshHost
import dev.zerotermux.ssh.SshHostDraft
import dev.zerotermux.ssh.SshKeyType
import dev.zerotermux.sync.SyncAppConfig
import dev.zerotermux.sync.SyncConflictChoice
import dev.zerotermux.sync.data.SyncMerge
import dev.zerotermux.terminal.TerminalTransport
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [RealSshBackend.delete] against fakes: the host store and key store are memory-backed,
 * the session host gets a scripted `connect`, so sessions, disconnects and the persisted
 * JSON can be checked without a server.
 */
class RealSshBackendTest {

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

    /** A [SshClientSession] whose disconnects the test counts. */
    private class FakeSession : SshClientSession {
        private val dropped = MutableSharedFlow<Throwable?>(replay = 1, extraBufferCapacity = 8)
        override val disconnected: Flow<Throwable?> = dropped
        val disconnects = AtomicInteger()
        val transports = CopyOnWriteArrayList<FakeTransport>()

        override suspend fun openTerminal(columns: Int, rows: Int): TerminalTransport =
            FakeTransport().also(transports::add)

        override suspend fun readOsRelease() = null

        override suspend fun openSftp(): SshFileStore = throw UnsupportedOperationException()

        override suspend fun disconnect() {
            disconnects.incrementAndGet()
        }

        fun drop() {
            dropped.tryEmit(IllegalStateException("connection lost"))
        }
    }

    /** One shell channel; [exit] reports the remote shell's exit status. */
    private class FakeTransport : TerminalTransport {
        private val _exitStatus = MutableStateFlow<Int?>(null)
        override val exitStatus: StateFlow<Int?> = _exitStatus
        private val _output = MutableSharedFlow<ByteArray>(extraBufferCapacity = 8)
        override val output: Flow<ByteArray> = _output
        val closes = AtomicInteger()

        override suspend fun write(bytes: ByteArray) = Unit
        override fun resize(columns: Int, rows: Int) = Unit
        override fun close() {
            closes.incrementAndGet()
        }

        fun exit(code: Int) {
            _exitStatus.value = code
        }
    }

    /** The stores, session host and backend one scenario shares. */
    private inner class Fixture {
        val hostStorage = MemoryStorage()
        val hostStore = SshHostStore(hostStorage, MemoryStorage())
        val keyStore = SshKeyStore(MemoryStorage(), MemorySealer(), showExamples = false)
        val made = CopyOnWriteArrayList<FakeSession>()
        var connectImpl: suspend (SshHost, SshConnectCallbacks) -> SshClientSession =
            { _, _ -> FakeSession().also(made::add) }
        val sessions = SshSessionHost(
            startService = {},
            connect = { host, callbacks -> connectImpl(host, callbacks) },
        )
        val backend = RealSshBackend(hostStore, keyStore, sessions, scope)
    }

    private fun draft(name: String, address: String, keyId: String? = null) = SshHostDraft(
        name = name,
        address = address,
        username = "user",
        port = 22,
        authentication = SshAuthentication(
            if (keyId == null) SshAuthMethod.Password else SshAuthMethod.Key,
            keyId,
        ),
    )

    private suspend fun awaitTrue(timeoutMs: Long = 20_000, ready: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!ready()) delay(25)
        }
    }

    private fun connectionOf(sessions: SshSessionHost, id: String): SshConnection =
        sessions.records.value.single { it.id == id }.connection

    private fun hostIds(json: String?): List<String> {
        val array = JSONArray(json)
        return (0 until array.length()).map { array.getJSONObject(it).getString("id") }
    }

    @Test(timeout = 30_000)
    fun `delete removes the host with its trusted key and disconnects its session`() = runBlocking {
        val f = Fixture()
        val key = f.keyStore.generateKey("laptop", SshKeyType.Ed25519, null)
        f.backend.save(null, draft("nas", "nas.local", key.id))
        val hostId = f.hostStore.hosts.value.single().id
        f.backend.trustHostKey(hostId, HostKey("ED25519", "SHA256:trusted"))
        assertEquals("SHA256:trusted", f.hostStore.hosts.value.single().hostKey?.fingerprint)

        val sessionId = f.backend.open(hostId)!!
        // The record reports Connected from the start; the shell channel still opens
        // asynchronously, and the exit below needs it.
        awaitTrue { f.made.single().transports.isNotEmpty() }
        val client = f.made.single()

        f.backend.delete(hostId)

        // The record — trusted host key included — is gone from memory and from disk.
        assertTrue(f.hostStore.hosts.value.isEmpty())
        assertTrue(SshHostJson.decode(f.hostStorage.getString("hosts")).isEmpty())
        assertTrue(f.backend.snapshot.value.hosts.isEmpty())
        // Its session's record leaves and the connection drops.
        assertTrue(f.sessions.records.value.isEmpty())
        assertTrue(f.backend.snapshot.value.sessions.isEmpty())
        awaitTrue { client.disconnects.get() == 1 }
        // The key the host signed in with is not the host's to take away.
        assertTrue(f.keyStore.keys.value.any { it.id == key.id })
    }

    @Test(timeout = 30_000)
    fun `delete removes an ended session's record too`() = runBlocking {
        val f = Fixture()
        f.backend.save(null, draft("nas", "nas.local"))
        val hostId = f.hostStore.hosts.value.single().id
        val sessionId = f.backend.open(hostId)!!
        // The record reports Connected from the start; the shell channel still opens
        // asynchronously, and the exit below needs it.
        awaitTrue { f.made.single().transports.isNotEmpty() }

        // The remote shell exits: the session stays listed as ended until it is closed.
        f.made.single().transports.single().exit(0)
        awaitTrue { connectionOf(f.sessions, sessionId) == SshConnection.Ended }
        assertEquals(1, f.sessions.records.value.size)

        f.backend.delete(hostId)

        assertTrue(f.sessions.records.value.isEmpty())
        assertTrue(f.backend.snapshot.value.sessions.isEmpty())
    }

    @Test(timeout = 30_000)
    fun `delete exports a host list the sync merge reads as a deletion`() = runBlocking {
        val f = Fixture()
        f.backend.save(null, draft("one", "one.local"))
        f.backend.save(null, draft("two", "two.local"))
        val keptId = f.hostStore.hosts.value.first { it.address == "two.local" }.id
        val droppedId = f.hostStore.hosts.value.first { it.address == "one.local" }.id
        // What both devices held after the last exchange.
        val base = SyncAppConfig(sshHostsJson = f.backend.exportHosts())

        f.backend.delete(droppedId)

        // The local list lost the host while the remote still matches the baseline, so the
        // merge resolves the deletion cleanly and the remote write carries it.
        val after = SyncAppConfig(sshHostsJson = f.backend.exportHosts())
        val merge = SyncMerge.mergeConfig(base, after, base)
        assertTrue(merge.conflicts.isEmpty())
        val merged = merge.config { SyncConflictChoice.Local }
        assertEquals(listOf(keptId), hostIds(merged.sshHostsJson))
    }

    @Test(timeout = 30_000)
    fun `a silent connect in flight when the host is deleted leaves no session`() = runBlocking {
        val f = Fixture()
        val connectStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        f.connectImpl = { _, _ ->
            connectStarted.complete(Unit)
            release.await()
            FakeSession().also(f.made::add)
        }
        f.backend.save(null, draft("nas", "nas.local"))
        val hostId = f.hostStore.hosts.value.single().id

        val opening = async { f.backend.open(hostId) }
        connectStarted.await()
        f.backend.delete(hostId)
        release.complete(Unit)

        // The connect finished into a host that no longer exists: no session survives.
        assertNull(opening.await())
        assertTrue(f.sessions.records.value.isEmpty())
        awaitTrue { f.made.single().disconnects.get() == 1 }
    }
}
