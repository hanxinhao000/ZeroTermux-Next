package dev.zerotermux.terminal.data

import dev.zerotermux.terminal.ObservableTransport
import dev.zerotermux.terminal.SessionFanout
import dev.zerotermux.terminal.SessionObserver
import dev.zerotermux.terminal.TerminalSize
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The byte stream a plugin gets for a session: the retained screen and live output in order,
 * the plugin's input through the ordered write path, and every way the access can end. The
 * stream is a loopback socket pair, which like the real one blocks the writer when the reader
 * stops, so the fan-out's overflow rule is what protects the session.
 */
class SessionAccessBridgeTest {

    private class FakeObservable : ObservableTransport {
        private val fanout = SessionFanout(this)
        private val outputChannel = Channel<ByteArray>(Channel.UNLIMITED)
        override val output: Flow<ByteArray> = outputChannel.receiveAsFlow()
        override val exitStatus = MutableStateFlow<Int?>(null)
        val written = CopyOnWriteArrayList<ByteArray>()
        val resizes = CopyOnWriteArrayList<TerminalSize>()

        override suspend fun write(bytes: ByteArray) {
            written += bytes
        }

        override fun resize(size: TerminalSize) {
            resizes += size
            fanout.resize(size)
        }

        override fun close() {
            outputChannel.close()
            fanout.end()
        }

        fun emit(bytes: ByteArray) {
            fanout.publish(bytes)
            outputChannel.trySend(bytes)
        }

        fun exit(status: Int) {
            exitStatus.value = status
            close()
        }

        override fun attachObserver(): SessionObserver = fanout.attach()
        override val observers: List<SessionObserver> get() = fanout.observers
        override var orderedWriter: (suspend (ByteArray) -> Unit)?
            get() = fanout.orderedWriter
            set(value) {
                fanout.orderedWriter = value
            }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val transport = FakeObservable()
    private lateinit var plugin: Socket
    private lateinit var host: Socket
    private val ends = CopyOnWriteArrayList<SessionAccessEnd>()
    private val ended = CountDownLatch(1)

    @Before
    fun connect() {
        ServerSocket(0).use { server ->
            plugin = Socket("127.0.0.1", server.localPort)
            host = server.accept()
        }
        plugin.soTimeout = 10_000
    }

    @After
    fun tearDown() {
        scope.cancel()
        plugin.close()
        host.close()
    }

    private fun bridge(): SessionAccessBridge = SessionAccessBridge(
        transport = transport,
        input = host.getInputStream(),
        output = host.getOutputStream(),
        scope = scope,
        closeStreams = {
            host.shutdownInput()
            host.close()
        },
        onEnded = {
            ends += it
            ended.countDown()
        },
    )

    private fun InputStream.readExactly(count: Int): String {
        val out = ByteArrayOutputStream()
        while (out.size() < count) {
            val read = read()
            check(read >= 0) { "stream ended after ${out.size()} of $count bytes" }
            out.write(read)
        }
        return out.toString(Charsets.UTF_8)
    }

    private suspend fun await(ready: () -> Boolean) = withTimeout(10_000) {
        while (!ready()) delay(10)
    }

    @Test(timeout = 20_000)
    fun theRetainedScreenComesFirstThenLiveOutputInOrder() {
        transport.emit("before\r\n".toByteArray())
        bridge().start()
        transport.emit("after\r\n".toByteArray())
        assertEquals("before\r\nafter\r\n", plugin.getInputStream().readExactly("before\r\nafter\r\n".length))
    }

    @Test(timeout = 20_000)
    fun theInputOfThePluginReachesTheSession() = runBlocking {
        bridge().start()
        plugin.getOutputStream().write("ls\r".toByteArray())
        plugin.getOutputStream().flush()
        await { transport.written.joinToString("") { String(it) } == "ls\r" }
    }

    @Test(timeout = 20_000)
    fun theEndOfTheSessionClosesTheStreamAfterTheLastOutputAndReportsTheStatus() {
        bridge().start()
        transport.emit("bye\r\n".toByteArray())
        transport.exit(3)
        val stream = plugin.getInputStream()
        assertEquals("bye\r\n", stream.readExactly(5))
        assertEquals(-1, stream.read())
        assertTrue(ended.await(10, TimeUnit.SECONDS))
        assertEquals(listOf<SessionAccessEnd>(SessionAccessEnd.Exited(3)), ends.toList())
    }

    @Test(timeout = 20_000)
    fun aSessionThatEndedBeforeTheAccessStillShowsItsLastScreen() {
        transport.emit("last\r\n".toByteArray())
        transport.exit(0)
        bridge().start()
        assertEquals("last\r\n", plugin.getInputStream().readExactly(6))
        assertTrue(ended.await(10, TimeUnit.SECONDS))
        assertEquals(listOf<SessionAccessEnd>(SessionAccessEnd.Exited(0)), ends.toList())
    }

    @Test(timeout = 20_000)
    fun thePluginClosingItsEndDetachesAndLeavesTheSessionRunning() = runBlocking {
        bridge().start()
        await { transport.observers.size == 1 }
        plugin.close()
        assertTrue(ended.await(10, TimeUnit.SECONDS))
        assertEquals(listOf<SessionAccessEnd>(SessionAccessEnd.Detached), ends.toList())
        assertTrue(transport.observers.isEmpty())
        assertEquals(null, transport.exitStatus.value)
    }

    @Test(timeout = 30_000)
    fun aPluginThatStopsReadingIsCutOffAlone() = runBlocking {
        bridge().start()
        val block = ByteArray(64 * 1024) { 'x'.code.toByte() }
        // Far more than the socket buffers and the observer's own buffer hold together.
        repeat(256) {
            transport.emit(block)
            delay(2)
        }
        val stream = plugin.getInputStream()
        val drain = ByteArray(8192)
        while (ends.isEmpty()) {
            if (stream.read(drain) < 0) break
        }
        assertTrue(ended.await(10, TimeUnit.SECONDS))
        assertEquals(listOf<SessionAccessEnd>(SessionAccessEnd.Overflowed), ends.toList())
        assertEquals(null, transport.exitStatus.value)
    }

    @Test(timeout = 20_000)
    fun closeDetachesWithoutReportingAnEnd() = runBlocking {
        val bridge = bridge()
        bridge.start()
        await { transport.observers.size == 1 }
        bridge.close()
        await { transport.observers.isEmpty() }
        assertEquals(-1, plugin.getInputStream().read())
        assertTrue(ends.isEmpty())
    }

    @Test(timeout = 20_000)
    fun aResizeReachesTheSession() {
        val bridge = bridge()
        bridge.resize(TerminalSize(100, 30, 800, 600))
        assertEquals(listOf(TerminalSize(100, 30, 800, 600)), transport.resizes.toList())
    }
}
