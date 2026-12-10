package dev.zerotermux.ssh.data

import dev.zerotermux.ssh.SshAuthMethod
import dev.zerotermux.ssh.SshAuthentication
import dev.zerotermux.ssh.SshConnectCallbacks
import dev.zerotermux.ssh.SshConnection
import dev.zerotermux.ssh.SshHost
import dev.zerotermux.terminal.TerminalTransport
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Drives [SshSessionHost] with a scripted `connect` instead of a server: each call produces a
 * [FakeSession] whose drop and channel exits the test controls, so reconnects, service starts
 * and session numbers can be checked without a network.
 */
class SshSessionHostTest {

    private val keyStore = SshKeyStore(MemoryStorage(), MemorySealer(), showExamples = false)

    private val sshHost = SshHost(
        id = "h1",
        name = "host",
        address = "example.com",
        username = "user",
        port = 22,
        authentication = SshAuthentication(SshAuthMethod.Password),
    )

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

    /** A [SshClientSession] whose disconnects and drops the test counts and triggers. */
    private class FakeSession : SshClientSession {
        // Replay keeps a drop that lands before the host's watcher subscribes.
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

        /** The connection dropping, as the client reports it to its watchers. */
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

    /** The host under test plus the fakes its injected lambdas call. */
    private inner class Fixture {
        val serviceStarts = AtomicInteger()
        val authNeeded = CopyOnWriteArrayList<String>()
        val made = CopyOnWriteArrayList<FakeSession>()
        var connectImpl: suspend (SshHost, SshConnectCallbacks) -> SshClientSession =
            { _, _ -> FakeSession().also(made::add) }
        val host = SshSessionHost(
            startService = { serviceStarts.incrementAndGet() },
            connect = { h, callbacks -> connectImpl(h, callbacks) },
        ).also { it.resolveHost = { id -> sshHost.takeIf { host -> host.id == id } } }
    }

    private suspend fun awaitTrue(timeoutMs: Long = 20_000, ready: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!ready()) delay(25)
        }
    }

    private fun connectionOf(host: SshSessionHost, id: String): SshConnection =
        host.records.value.single { it.id == id }.connection

    @Test(timeout = 30_000)
    fun `a successful reconnect drops the replaced client, not the new one`() = runBlocking {
        val f = Fixture()
        val id = f.host.open(sshHost, null, keyStore)!!
        awaitTrue { connectionOf(f.host, id) == SshConnection.Connected }
        val first = f.made.single()

        first.drop()
        // The loop sleeps before each attempt; the second client must serve the channel.
        awaitTrue { f.made.size >= 2 }
        awaitTrue { connectionOf(f.host, id) == SshConnection.Connected }

        val second = f.made[1]
        // The replaced client disconnects off the swap's lock; give a wrong target time to show.
        awaitTrue { first.disconnects.get() == 1 }
        delay(300)
        assertEquals(0, second.disconnects.get())
    }

    @Test(timeout = 30_000)
    fun `the foreground service starts again when sessions return after zero`() = runBlocking {
        val f = Fixture()
        val first = f.host.open(sshHost, null, keyStore)!!
        awaitTrue { f.host.runningCount.value == 1 }
        assertEquals(1, f.serviceStarts.get())

        f.host.close(first)
        awaitTrue { f.host.runningCount.value == 0 }

        val second = f.host.open(sshHost, null, keyStore)!!
        awaitTrue { f.host.runningCount.value == 1 }
        assertEquals(2, f.serviceStarts.get())
    }

    @Test(timeout = 30_000)
    fun `session numbers never repeat on the same host`() = runBlocking {
        val f = Fixture()
        val id1 = f.host.open(sshHost, null, keyStore)!!
        val id2 = f.host.open(sshHost, null, keyStore)!!
        f.host.close(id1)
        val id3 = f.host.open(sshHost, null, keyStore)!!

        val numbers = f.host.records.value.associate { it.id to it.number }
        assertEquals(3, numbers.getValue(id3))
        assertEquals(setOf(2, 3), numbers.values.toSet())
    }

    @Test(timeout = 60_000)
    fun `a channel exit racing its setup still ends the session`() = runBlocking {
        val f = Fixture()
        // The exit lands while the channel setup is still in flight; the session must end
        // all the same — a late setup completion may not resurrect it.
        repeat(200) {
            val id = f.host.open(sshHost, null, keyStore)!!
            val session = f.made.last()
            awaitTrue { session.transports.isNotEmpty() }
            session.transports.single().exit(0)
            awaitTrue { connectionOf(f.host, id) == SshConnection.Ended }
            f.host.close(id)
        }
    }

    @Test(timeout = 30_000)
    fun `reconnect clears the cached password when the host endpoint changed`() = runBlocking {
        val f = Fixture()
        val id = f.host.open(sshHost, "old-secret", keyStore)!!
        awaitTrue { connectionOf(f.host, id) == SshConnection.Connected }
        val first = f.made.single()

        val seenPasswords = CopyOnWriteArrayList<String?>()
        f.connectImpl = { _, callbacks ->
            seenPasswords += callbacks.password()
            FakeSession().also(f.made::add)
        }
        val movedHost = sshHost.copy(address = "new-host.example.com")
        f.host.resolveHost = { hostId -> movedHost.takeIf { it.id == hostId } }

        first.drop()
        awaitTrue { seenPasswords.isNotEmpty() }
        assertEquals(listOf<String?>(null), seenPasswords)
    }
}
