package dev.zerotermux.environment.data

import dev.zerotermux.environment.ApiSocketChannel
import dev.zerotermux.environment.TermuxApiSocketIntents
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TermuxApiSocketBrokerTest {

    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var env: File
    private lateinit var opener: FakeOpener
    private lateinit var broker: TermuxApiSocketBroker
    private var clock = 0L

    private val plugin = "dev.zerotermux.api"

    private class FakeConnection(val address: ApiSocketAddress) : ApiSocketConnection {
        override val descriptor = FileDescriptor()
        var closed = false
        val sent = mutableListOf<FileDescriptor>()
        var failSend = false

        override fun sendDescriptor(descriptor: FileDescriptor) {
            if (failSend) throw IOException("Broken pipe")
            sent += descriptor
        }

        override fun close() {
            closed = true
        }
    }

    private class FakeOpener : ApiSocketOpener {
        val opened = mutableListOf<FakeConnection>()
        var refuse = false

        override fun open(address: ApiSocketAddress): ApiSocketConnection {
            if (refuse) throw IOException("Connection refused")
            return FakeConnection(address).also { opened += it }
        }
    }

    @Before
    fun setUp() {
        env = File(temp.root, "environments/7").apply { mkdirs() }
        opener = FakeOpener()
        var token = 0
        broker = TermuxApiSocketBroker(
            isOwnPackage = { it == plugin || it == "dev.zerotermux.boot" },
            opener = opener,
            nextToken = { "api-${++token}" },
            now = { clock },
        )
    }

    private fun call(
        output: String? = "out-sock",
        input: String? = "in-sock",
        target: String = plugin,
        method: String = "BatteryStatus",
    ): List<String> = buildList {
        add("broadcast")
        input?.let { addAll(listOf("--es", "socket_input", it)) }
        output?.let { addAll(listOf("--es", "socket_output", it)) }
        addAll(listOf("-n", "$target/com.termux.api.TermuxApiReceiver", "--es", "api_method", method))
    }

    private fun forwarded(args: List<String>): List<String> =
        (broker.forward(args, env) as? TermuxFileBroker.Forwarded.Ready)?.args ?: throw AssertionError("expected Ready")

    private fun connect(
        token: String = "api-1",
        callers: List<String> = listOf(plugin),
        channel: ApiSocketChannel = ApiSocketChannel.Output,
        keep: Boolean = false,
    ): FileDescriptor? {
        var handed: FileDescriptor? = null
        broker.connect(token, callers, channel, keep) { handed = it }
        return handed
    }

    @Test
    fun aCallToAPluginGetsALeaseTokenAndNothingIsConnectedYet() {
        val args = call()
        val result = forwarded(args)

        assertEquals(args + listOf("--es", TermuxApiSocketIntents.LEASE_EXTRA, "api-1"), result)
        assertEquals(1, broker.liveLeases())
        // A connection made now would make the client forward the terminal's input into nothing.
        assertTrue(opener.opened.isEmpty())
    }

    @Test
    fun callsThatAreNotTermuxApiCallsToAPluginPassThroughUnchanged() {
        val noSocket = call(output = null, input = null)
        assertEquals(noSocket, forwarded(noSocket))
        val foreign = call(target = "com.example.other")
        assertEquals(foreign, forwarded(foreign))
        val noTarget = listOf("broadcast", "--es", "socket_output", "out-sock")
        assertEquals(noTarget, forwarded(noTarget))
        assertEquals(0, broker.liveLeases())
    }

    @Test
    fun theOutputSocketIsConnectedWhenAskedAndTheMainAppsEndIsClosedAfterTheHandOver() {
        forwarded(call())
        val handed = connect()

        val connection = opener.opened.single()
        assertSame(connection.descriptor, handed)
        assertEquals(ApiSocketAddress.Abstract("out-sock"), connection.address)
        // The client reads the output until the end; the main app must not hold the other copy open.
        assertTrue(connection.closed)
    }

    @Test
    fun theInputSocketIsConnectedOnlyWhenAsked() {
        forwarded(call())
        connect()
        assertEquals(1, opener.opened.size)

        connect(channel = ApiSocketChannel.Input)
        assertEquals(ApiSocketAddress.Abstract("in-sock"), opener.opened[1].address)
    }

    @Test
    fun aCallWithoutInputHasNoInputSocket() {
        forwarded(call(input = null))
        val e = assertThrows(IllegalStateException::class.java) { connect(channel = ApiSocketChannel.Input) }
        assertTrue(e.message!!.contains("Input"))
        assertTrue(opener.opened.isEmpty())
    }

    @Test
    fun aChannelIsHandedOverOnce() {
        forwarded(call())
        connect()
        assertThrows(IllegalStateException::class.java) { connect() }
        assertEquals(1, opener.opened.size)
    }

    @Test
    fun aLeaseBelongsToThePackageItWasAddressedTo() {
        forwarded(call())
        assertThrows(SecurityException::class.java) { connect(callers = listOf("dev.zerotermux.boot")) }
        assertThrows(SecurityException::class.java) { broker.release("api-1", listOf("com.example.other")) }
        assertThrows(SecurityException::class.java) {
            broker.sendDescriptor("api-1", listOf("dev.zerotermux.boot"), FileDescriptor())
        }
        assertEquals(1, broker.liveLeases())
        assertTrue(opener.opened.isEmpty())
    }

    @Test
    fun anUnknownOrEndedTokenIsRefusedAndReleasingItAgainDoesNothing() {
        assertThrows(IllegalStateException::class.java) { connect(token = "nope") }
        forwarded(call())
        broker.release("api-1", listOf(plugin))
        assertEquals(0, broker.liveLeases())
        broker.release("api-1", listOf(plugin))
        assertThrows(IllegalStateException::class.java) { connect() }
    }

    @Test
    fun aRefusedConnectionIsReportedWithTheMarkerThePluginRecognizes() {
        forwarded(call())
        opener.refuse = true
        val e = assertThrows(IllegalStateException::class.java) { connect() }
        assertEquals("java.io.IOException: Connection refused", e.message)
    }

    @Test
    fun aKeptOutputConnectionCarriesDescriptorsUntilTheLeaseEnds() {
        forwarded(call())
        connect(keep = true)
        val connection = opener.opened.single()
        assertFalse(connection.closed)

        val usb = FileDescriptor()
        broker.sendDescriptor("api-1", listOf(plugin), usb)
        assertEquals(listOf(usb), connection.sent)

        broker.release("api-1", listOf(plugin))
        assertTrue(connection.closed)
    }

    @Test
    fun descriptorsCannotBeSentWithoutAKeptConnection() {
        forwarded(call())
        assertThrows(IllegalStateException::class.java) {
            broker.sendDescriptor("api-1", listOf(plugin), FileDescriptor())
        }
        connect()
        assertThrows(IllegalStateException::class.java) {
            broker.sendDescriptor("api-1", listOf(plugin), FileDescriptor())
        }
    }

    @Test
    fun onlyTheOutputSocketCanBeKept() {
        forwarded(call())
        assertThrows(IllegalStateException::class.java) { connect(channel = ApiSocketChannel.Input, keep = true) }
        assertTrue(opener.opened.isEmpty())
    }

    @Test
    fun aFailedDescriptorSendIsReportedWithTheIoMarker() {
        forwarded(call())
        connect(keep = true)
        opener.opened.single().failSend = true
        val e = assertThrows(IllegalStateException::class.java) {
            broker.sendDescriptor("api-1", listOf(plugin), FileDescriptor())
        }
        assertEquals("java.io.IOException: Broken pipe", e.message)
    }

    @Test
    fun aLeaseNobodyEndsIsDroppedWithItsKeptConnectionWhenTheNextCallArrives() {
        forwarded(call())
        connect(keep = true)
        val kept = opener.opened.single()

        clock = TermuxApiSocketBroker.TTL_MILLIS + 1
        forwarded(call())

        assertEquals(1, broker.liveLeases())
        assertTrue(kept.closed)
        assertThrows(IllegalStateException::class.java) { connect(token = "api-1", keep = false) }
    }

    @Test
    fun aLeaseWithinItsLifetimeSurvivesTheNextCall() {
        forwarded(call())
        clock = TermuxApiSocketBroker.TTL_MILLIS - 1
        forwarded(call())
        assertEquals(2, broker.liveLeases())
    }

    @Test
    fun aSocketFileInsideTheEnvironmentIsConnectedAtTheHostFile() {
        val run = File(env, "files/usr/var/run").apply { mkdirs() }
        val socketFile = File(run, "api.sock").apply { writeText("") }
        forwarded(call(output = "/data/data/com.termux/files/usr/var/run/api.sock", input = null))
        connect()
        assertEquals(ApiSocketAddress.Filesystem(socketFile), opener.opened.single().address)
    }

    @Test
    fun aSocketFileOutsideTheEnvironmentRefusesTheCall() {
        val refused = broker.forward(call(output = "/data/local/tmp/api.sock", input = null), env)
        val output = (refused as TermuxFileBroker.Forwarded.Refused).output
        assertTrue(output.startsWith(TermuxFileBroker.ERROR_PREFIX))
        assertEquals(0, broker.liveLeases())
    }

    @Test
    fun aMissingSocketFileRefusesTheCall() {
        assertTrue(
            broker.forward(call(output = "/data/data/com.termux/files/usr/var/run/none.sock", input = null), env)
                is TermuxFileBroker.Forwarded.Refused,
        )
    }

    @Test
    fun channelCodesRoundTripAndUnknownCodesAreRejected() {
        ApiSocketChannel.entries.forEach { assertSame(it, ApiSocketChannel.ofCode(it.code)) }
        assertNull(ApiSocketChannel.ofCode(9))
    }
}
