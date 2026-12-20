package dev.zerotermux.server.data

import dev.zerotermux.access.AccessPermission
import dev.zerotermux.access.ServicePermission
import dev.zerotermux.access.data.AccessSealer
import dev.zerotermux.access.data.AccessTemplateStore
import dev.zerotermux.access.data.McpServiceStore
import dev.zerotermux.access.data.RemoteAccessStore
import dev.zerotermux.common.RepairSession
import dev.zerotermux.remote.RemoteBackend
import dev.zerotermux.remote.RemoteEvents
import dev.zerotermux.remote.RemoteSession
import dev.zerotermux.remote.RemoteTerminalObserver
import dev.zerotermux.remote.data.PairingManager
import dev.zerotermux.remote.data.RemoteAssets
import dev.zerotermux.remote.data.RemoteCertificates
import dev.zerotermux.remote.data.RemoteRequestHandler
import dev.zerotermux.remote.data.RemoteTls
import dev.zerotermux.server.AccessListenerError
import dev.zerotermux.server.AccessServerStatus
import dev.zerotermux.server.McpEndpointReply
import dev.zerotermux.ssh.data.KeyValueStorage
import dev.zerotermux.ssh.data.PrivateKeySealer
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import javax.net.ssl.SSLContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * `AccessServer` reconcile over fake stores and a scripted [LanAddressSource]: MCP binds
 * the LAN addresses the source reports plus loopback, so it runs with no network; remote
 * access binds the LAN addresses only and reports `NoNetwork` without one. A network
 * change rebinds the LAN address and keeps loopback connections open. Sockets are real —
 * the tests bind loopback addresses the fake source hands out, so `SocketListener`'s
 * accept loops and HTTP phase run for real.
 */
class AccessServerTest {

    private class MemoryStorage : KeyValueStorage {
        val values = mutableMapOf<String, String>()
        override fun getString(key: String): String? = values[key]
        override fun putString(key: String, value: String) {
            values[key] = value
        }
        override fun remove(key: String) {
            values.remove(key)
        }
    }

    private class ReversingSealer : PrivateKeySealer {
        override fun seal(plain: ByteArray): ByteArray = plain.reversedArray()
        override fun open(sealed: ByteArray): ByteArray = sealed.reversedArray()
    }

    private class FailingOpenSealer : PrivateKeySealer {
        override fun seal(plain: ByteArray): ByteArray = plain.copyOf()
        override fun open(sealed: ByteArray): ByteArray =
            throw IllegalStateException("keystore key lost")
    }

    /** A [LanAddressSource] the test rewrites; [changeTo] fires the watch callback. */
    private class FakeLanSource(vararg initial: String) : LanAddressSource {
        @Volatile var addresses = initial.map { InetAddress.getByName(it) }
        @Volatile private var onChange: (() -> Unit)? = null

        override fun current(): List<InetAddress> = addresses

        override fun watch(onChange: () -> Unit): AutoCloseable {
            this.onChange = onChange
            return AutoCloseable { this.onChange = null }
        }

        fun changeTo(vararg addresses: String) {
            this.addresses = addresses.map { InetAddress.getByName(it) }
            onChange?.invoke()
        }
    }

    private class EmptyBackend : RemoteBackend {
        override fun sessions(): List<RemoteSession> = emptyList()
        override fun attachTerminal(sessionId: Long): RemoteTerminalObserver? = null
    }

    private val scopes = mutableListOf<CoroutineScope>()
    private val servers = mutableListOf<AccessServer>()
    private val heldPorts = mutableListOf<ServerSocket>()

    @After
    fun tearDown() {
        servers.forEach { it.close() }
        scopes.forEach { it.cancel() }
        heldPorts.forEach { runCatching { it.close() } }
    }

    private fun newServer(
        lan: FakeLanSource,
        mcpPort: Int? = null,
        remotePort: Int? = null,
        remoteSealer: PrivateKeySealer = ReversingSealer(),
        tlsProvider: (() -> SSLContext?)? = null,
        repairMode: StateFlow<RepairSession?> = MutableStateFlow(null),
    ): AccessServer {
        val mcpStore = McpServiceStore(MemoryStorage(), AccessSealer(ReversingSealer()))
        val remoteStore = RemoteAccessStore(MemoryStorage(), AccessSealer(remoteSealer))
        val templateStore = AccessTemplateStore(MemoryStorage())
        mcpPort?.let { mcpStore.setPort(it) }
        remotePort?.let { remoteStore.setPort(it) }
        val pairing = PairingManager(remoteStore)
        val remoteHandler = RemoteRequestHandler(
            store = remoteStore,
            pairing = pairing,
            backend = EmptyBackend(),
            templates = { emptyList() },
            assets = RemoteAssets { null },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also(scopes::add)
        return AccessServer(
            mcpStore = mcpStore,
            remoteStore = remoteStore,
            templateStore = templateStore,
            remoteHandler = remoteHandler,
            pairingManager = pairing,
            mcpHandler = { McpEndpointReply.Accepted },
            events = RemoteEvents { emptyFlow() },
            remoteAccessName = { "Remote access" },
            tlsProvider = tlsProvider ?: { RemoteTls.sslContext(remoteStore) },
            lanSource = lan,
            scope = scope,
            repairMode = repairMode,
        ).also { servers += it }
    }

    private fun AccessServer.awaitStatus(timeoutMs: Long = 10_000, condition: (AccessServerStatus) -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition(status.value)) {
            if (System.currentTimeMillis() > deadline) {
                fail("status did not reach the expected state: ${status.value}")
            }
            Thread.sleep(10)
        }
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    private fun holdPort(address: String, port: Int) {
        heldPorts += ServerSocket().apply {
            reuseAddress = false
            bind(InetSocketAddress(InetAddress.getByName(address), port))
        }
    }

    /** The same probe `SocketListener.bind` makes implicitly: can this host bind ::1? */
    private fun ipv6LoopbackBindable(): Boolean = try {
        ServerSocket().use { it.bind(InetSocketAddress(InetAddress.getByName("::1"), 0)) }
        true
    } catch (_: IOException) {
        false
    }

    private fun loopbackSocket(port: Int): Socket = Socket().apply {
        connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 2_000)
        soTimeout = 5_000
    }

    /** Sends [request] on a fresh connection and returns only its status line. */
    private fun statusLineOf(port: Int, request: String): String = loopbackSocket(port).use { socket ->
        socket.getOutputStream().write(request.toByteArray())
        socket.getOutputStream().flush()
        readHead(socket.getInputStream()).lineSequence().first()
    }

    /** Sends a GET on an open [socket] and consumes the whole reply, so the socket can be reused. */
    private fun getOn(socket: Socket): String {
        socket.getOutputStream().write("GET / HTTP/1.1\r\nHost: test\r\n\r\n".toByteArray())
        socket.getOutputStream().flush()
        val input = socket.getInputStream()
        val head = readHead(input)
        val length = Regex("(?im)^content-length: *(\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: 0
        repeat(length) { input.read() }
        return head.lineSequence().first()
    }

    private fun readHead(input: java.io.InputStream): String {
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val byte = input.read()
            if (byte < 0) break
            head.append(byte.toChar())
        }
        return head.toString()
    }

    @Test
    fun disabledListenersBindNothing() {
        val server = newServer(FakeLanSource("127.0.0.1"))
        // Disabled listeners have no observable transition; give the init reconcile a
        // moment, then the empty status must be the settled one.
        Thread.sleep(500)
        val status = server.status.value
        assertTrue(status.mcp.addresses.isEmpty())
        assertFalse(status.mcp.running)
        assertNull(status.mcp.error)
        assertTrue(status.remoteAccess.addresses.isEmpty())
        assertFalse(status.remoteAccess.running)
        assertNull(status.remoteAccess.error)
    }

    @Test
    fun enabledMcpBindsEveryLanAddressAndLoopback() {
        val port = freePort()
        val server = newServer(FakeLanSource("127.0.0.2"), mcpPort = port)
        val mcpStore = server.mcpStore
        mcpStore.setEnabled(true)

        server.awaitStatus { it.mcp.running }
        val mcp = server.status.value.mcp
        val expected = mutableSetOf("127.0.0.1", "127.0.0.2")
        if (ipv6LoopbackBindable()) expected += InetAddress.getByName("::1").hostAddress
        assertEquals(expected, mcp.addresses.toSet())
        assertEquals(port, mcp.port)
        assertNull(mcp.error)
    }

    @Test
    fun networkChangeRebindsTheLanAddressAndKeepsLoopback() {
        val port = freePort()
        val lan = FakeLanSource("127.0.0.2")
        val server = newServer(lan, mcpPort = port)
        server.mcpStore.setEnabled(true)
        server.awaitStatus { it.mcp.addresses.contains("127.0.0.2") }

        // The LAN address is gone: its socket closes, and loopback stays bound.
        lan.changeTo()
        server.awaitStatus { !it.mcp.addresses.contains("127.0.0.2") }
        assertTrue(server.status.value.mcp.running)
        assertTrue(server.status.value.mcp.addresses.contains("127.0.0.1"))

        // A client still on the old LAN address is refused: the socket was closed, not leaked.
        val stale = Socket()
        try {
            stale.connect(InetSocketAddress(InetAddress.getByName("127.0.0.2"), port), 1_000)
            fail("old LAN address still accepts connections")
        } catch (expected: java.net.ConnectException) {
        } finally {
            stale.close()
        }
    }

    @Test
    fun loopbackConnectionSurvivesLanChange() {
        val port = freePort()
        val lan = FakeLanSource("127.0.0.2")
        val server = newServer(lan, mcpPort = port)
        server.mcpStore.setEnabled(true)
        server.awaitStatus { it.mcp.running }

        // A client on this device keeps its connection while the LAN address moves.
        loopbackSocket(port).use { socket ->
            assertTrue(getOn(socket).startsWith("HTTP/1.1 404"))
            lan.changeTo()
            server.awaitStatus { !it.mcp.addresses.contains("127.0.0.2") }
            assertTrue(getOn(socket).startsWith("HTTP/1.1 404"))
        }
    }

    @Test
    fun loopbackRequestWithoutTokenIsRejected() {
        val port = freePort()
        val server = newServer(FakeLanSource(), mcpPort = port)
        val service = server.mcpStore.addService(
            "claude",
            ServicePermission.Custom(AccessPermission(fullAccess = true)),
        )
        server.mcpStore.setEnabled(true)
        server.awaitStatus { it.mcp.running }

        val path = "/mcp/${service.pathSegment}"
        val body = "{}"
        val anonymous = "POST $path HTTP/1.1\r\nHost: test\r\nContent-Type: application/json\r\n" +
            "Content-Length: ${body.length}\r\n\r\n$body"
        assertTrue(statusLineOf(port, anonymous).startsWith("HTTP/1.1 401"))

        val token = server.mcpStore.accessToken(service.id)
        assertNotNull(token)
        val authorized = anonymous.replace(
            "Host: test\r\n",
            "Host: test\r\nAuthorization: Bearer $token\r\n",
        )
        assertFalse(statusLineOf(port, authorized).startsWith("HTTP/1.1 401"))
    }

    @Test
    fun noNetworkStillBindsLoopbackForMcp() {
        val server = newServer(FakeLanSource(), mcpPort = freePort())
        server.mcpStore.setEnabled(true)

        server.awaitStatus { it.mcp.running }
        val mcp = server.status.value.mcp
        assertNull(mcp.error)
        assertTrue(mcp.addresses.contains("127.0.0.1"))
        assertTrue(mcp.addresses.all { InetAddress.getByName(it).isLoopbackAddress })
    }

    @Test
    fun noNetworkKeepsRemoteAccessDown() {
        val server = newServer(
            FakeLanSource(),
            remotePort = freePort(),
            tlsProvider = { SSLContext.getDefault() },
        )
        server.remoteStore.setEnabled(true)

        server.awaitStatus { it.remoteAccess.error == AccessListenerError.NoNetwork }
        val remote = server.status.value.remoteAccess
        assertFalse(remote.running)
        assertTrue(remote.addresses.isEmpty())
    }

    @Test
    fun lanReturnAddsTheLanAddressToTheRunningLoopback() {
        val port = freePort()
        val lan = FakeLanSource()
        val server = newServer(lan, mcpPort = port)
        server.mcpStore.setEnabled(true)
        server.awaitStatus { it.mcp.running }

        lan.changeTo("127.0.0.2")
        server.awaitStatus { it.mcp.addresses.contains("127.0.0.2") }
        assertTrue(server.status.value.mcp.running)
        assertTrue(server.status.value.mcp.addresses.contains("127.0.0.1"))
        assertNull(server.status.value.mcp.error)
    }

    @Test
    fun networkLossAlwaysSettlesOnTheReason() {
        // Each unbind publishes from the runtime collector while reconcile publishes the
        // reason; whichever publishes last, the settled status must carry the reason. A
        // fresh server per round: rebinding the same port over and over lets another
        // socket on the machine take it between two binds, which says nothing about this.
        repeat(20) {
            val lan = FakeLanSource("127.0.0.1")
            // Remote access: MCP stays up on loopback without a network, so it has no such reason.
            val server = newServer(lan, remotePort = freePort(), tlsProvider = { SSLContext.getDefault() })
            server.remoteStore.setEnabled(true)
            server.awaitStatus { it.remoteAccess.running }
            lan.changeTo()
            server.awaitStatus { it.remoteAccess.error == AccessListenerError.NoNetwork && !it.remoteAccess.running }
            server.close()
        }
    }

    @Test
    fun repairModeHoldsAnEnabledListenerUntilItEnds() {
        val repairMode = MutableStateFlow<RepairSession?>(RepairSession.Manual)
        val server = newServer(FakeLanSource("127.0.0.1"), mcpPort = freePort(), repairMode = repairMode)
        server.mcpStore.setEnabled(true)

        // Switched on, yet nothing binds and the foreground service has nothing to keep up.
        server.awaitStatus { it.mcp.error == AccessListenerError.RepairMode }
        val held = server.status.value.mcp
        assertTrue(held.enabled)
        assertFalse(held.running)
        assertFalse(held.serving)
        assertTrue(held.addresses.isEmpty())

        repairMode.value = null
        server.awaitStatus { it.mcp.running }
        assertNull(server.status.value.mcp.error)
        assertTrue(server.status.value.mcp.serving)
    }

    @Test
    fun occupiedPortReportsBindFailed() {
        val port = freePort()
        holdPort("127.0.0.1", port)
        if (ipv6LoopbackBindable()) holdPort("::1", port)
        val server = newServer(FakeLanSource("127.0.0.1"), mcpPort = port)
        server.mcpStore.setEnabled(true)

        server.awaitStatus { it.mcp.error == AccessListenerError.BindFailed }
        assertFalse(server.status.value.mcp.running)
    }

    @Test
    fun remoteWithoutCertificateReportsNoCertificate() {
        val server = newServer(FakeLanSource("127.0.0.1"), remotePort = freePort())
        server.remoteStore.setEnabled(true)

        // The missing certificate outranks the network state, matching reconcile order.
        server.awaitStatus { it.remoteAccess.error == AccessListenerError.NoCertificate }
        assertFalse(server.status.value.remoteAccess.running)
    }

    @Test
    fun remoteWithUnreadableSealedKeyReportsNoCertificate() {
        val server = newServer(
            FakeLanSource("127.0.0.1"),
            remotePort = freePort(),
            remoteSealer = FailingOpenSealer(),
        )
        RemoteCertificates(server.remoteStore).generateSelfSigned()
        server.remoteStore.setEnabled(true)

        server.awaitStatus { it.remoteAccess.error == AccessListenerError.NoCertificate }
        assertFalse(server.status.value.remoteAccess.running)
    }

    @Test
    fun remoteBindsWhenTlsContextExists() {
        val port = freePort()
        val server = newServer(
            FakeLanSource("127.0.0.1"),
            remotePort = port,
            tlsProvider = { SSLContext.getDefault() },
        )
        server.remoteStore.setEnabled(true)

        server.awaitStatus { it.remoteAccess.running }
        val remote = server.status.value.remoteAccess
        assertEquals(listOf("127.0.0.1"), remote.addresses)
        assertNull(remote.error)
    }

    @Test
    fun acceptedConnectionAnswersHttpAndReportsClients() {
        val port = freePort()
        val server = newServer(FakeLanSource("127.0.0.1"), mcpPort = port)
        server.mcpStore.setEnabled(true)
        server.awaitStatus { it.mcp.running }

        // The bare TCP connect is enough for the accept loop to count the client; the
        // HTTP phase then waits for a request, so the count stays observable.
        val socket = Socket()
        socket.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 2_000)
        socket.soTimeout = 5_000
        try {
            server.awaitStatus { it.mcp.connectedClients == 1 }
            assertNotNull(server.status.value.mcp.lastConnectedAt)

            socket.getOutputStream().write(
                "GET / HTTP/1.1\r\nHost: test\r\n\r\n".toByteArray(),
            )
            socket.getOutputStream().flush()
            val reply = StringBuilder()
            val buffer = ByteArray(4 * 1024)
            while (!reply.contains("\r\n\r\n")) {
                val read = socket.getInputStream().read(buffer)
                if (read < 0) break
                reply.append(String(buffer, 0, read, Charsets.UTF_8))
            }
            assertTrue(reply.toString().startsWith("HTTP/1.1 404"))
        } finally {
            socket.close()
        }
        // The closed connection leaves the live count once its handler finishes.
        server.awaitStatus { it.mcp.connectedClients == 0 }
    }
}
