package dev.zerotermux.plugins.data.program

import dev.zerotermux.plugins.ProgramEnd
import dev.zerotermux.plugins.ProgramKey
import dev.zerotermux.plugins.ProgramLimits
import dev.zerotermux.plugins.ProgramRun
import dev.zerotermux.plugins.ProgramStartReason
import dev.zerotermux.plugins.ProgramState
import dev.zerotermux.plugins.ProgramUnavailableReason
import dev.zerotermux.plugins.data.PluginRegionRegistry
import dev.zerotermux.plugins.data.rpc.RpcCodec
import dev.zerotermux.plugins.data.rpc.RpcDecoded
import dev.zerotermux.plugins.data.rpc.RpcMessage
import dev.zerotermux.plugins.data.rpc.RpcResult
import dev.zerotermux.plugins.region.RegionBehavior
import dev.zerotermux.plugins.region.RegionDeclaration
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.region.RegionOrder
import dev.zerotermux.plugins.region.RegionSource
import dev.zerotermux.verify.VirtualTime
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A scripted stand-in for a program process: it answers the host the way the test says. */
private class FakeProgram(private val script: FakeProgram.(RpcMessage) -> Unit) : ProgramProcess {
    val received = CopyOnWriteArrayList<RpcMessage>()
    @Volatile var terminated = false
    @Volatile var inputClosed = false
    private var onBytes: ((ByteArray, Int, Int) -> Unit)? = null
    private var onEnded: ((Int?) -> Unit)? = null
    private val ended = java.util.concurrent.atomic.AtomicBoolean(false)
    override val stderrTail: String get() = "fake stderr"

    override fun start(onBytes: (ByteArray, Int, Int) -> Unit, onEnded: (Int?) -> Unit) {
        this.onBytes = onBytes
        this.onEnded = onEnded
    }

    override fun write(bytes: ByteArray) {
        if (ended.get()) throw IOException("process gone")
        val decoded = RpcCodec.decode(String(bytes).trimEnd('\n')) as RpcDecoded.Message
        received += decoded.message
        script(decoded.message)
    }

    override fun closeInput() { inputClosed = true }

    override suspend fun terminate(): IOException? {
        terminated = true
        exit(137)
        return null
    }

    fun say(line: String) = (line + "\n").toByteArray().let { onBytes?.invoke(it, 0, it.size) }

    fun exit(code: Int) {
        if (ended.compareAndSet(false, true)) onEnded?.invoke(code)
    }

    fun methods() = received.mapNotNull { (it as? RpcMessage.Request)?.method ?: (it as? RpcMessage.Notification)?.method }
}

class ProgramInstanceTest {
    // Every delay and timeout of the instance runs on this virtual clock; with
    // real time the 60 ms to 400 ms limits below were races against the machine's load.
    private val time = VirtualTime()
    private val scope = CoroutineScope(SupervisorJob() + time)
    private val open = RegionId("session.open", 1)
    private val key = ProgramKey("dev.example.p", 7)
    private val registry = PluginRegionRegistry()
    private val runs = CopyOnWriteArrayList<ProgramRun>()
    private val launches = AtomicInteger()
    private val processes = CopyOnWriteArrayList<FakeProgram>()
    @Volatile private var blocked: ProgramUnavailableReason? = null
    @Volatile private var makeProcess: () -> FakeProgram? = { good() }

    private val limits = ProgramLimits(
        handshakeTimeoutMs = 400, shutdownTimeoutMs = 300, exitGraceMs = 200, idleStopMs = 60_000,
        backoffMs = listOf(60, 120, 240), crashWindowMs = 5_000, stableRunMs = 5_000,
        maxViolations = 3, maxConsecutiveTimeouts = 2,
    )

    private fun test(body: suspend () -> Unit) = time.run(body)

    @After
    fun tearDown() = scope.coroutineContext[Job]!!.cancel()

    /** Answers `initialize` with registrations, `shutdown` with null, and exits on `exit`. */
    private fun good(
        registrations: JSONArray = JSONArray().put(
            JSONObject().put("region", "session.open@1").put("behaviors", JSONArray().put("observe")),
        ),
        protocol: Int = 3,
    ) = FakeProgram { message ->
        if (message is RpcMessage.Request && message.method == "initialize") {
            say("""{"jsonrpc":"2.0","id":${message.id},"result":{"protocol":$protocol,"registrations":$registrations}}""")
        } else if (message is RpcMessage.Request && message.method == "shutdown") {
            say("""{"jsonrpc":"2.0","id":${message.id},"result":null}""")
        } else if (message is RpcMessage.Notification && message.method == "exit") {
            exit(0)
        }
    }

    private fun instance(
        limits: ProgramLimits = this.limits,
        api: ProgramApi = object : ProgramApi {},
        scriptRegion: (ProgramKey, RegionId) -> Boolean = { _, _ -> false },
    ): ProgramInstance {
        registry.declare(
            key.pluginId, 1L,
            listOf(RegionDeclaration(open, setOf(RegionBehavior.Observe), RegionOrder.Normal, RegionSource.Schema3)),
        )
        val launcher = ProgramLauncher { _, _ ->
            launches.incrementAndGet()
            makeProcess()?.also { processes += it }?.let { ProgramLaunch(it, JSONObject().put("protocol", 3)) }
        }
        return ProgramInstance(
            key, scope, launcher, registry, api, limits, dev.zerotermux.plugins.region.RegionContracts.catalog,
            blocker = { blocked }, scriptRegion = scriptRegion, listener = { runs += it },
            clock = { time.now },
        )
    }

    /** Waits in virtual time, so a loaded machine cannot make a deadline come early. */
    private suspend fun awaitState(instance: ProgramInstance, what: String, check: (ProgramState) -> Boolean) {
        try {
            withTimeout(4000) { while (!check(instance.state.value)) delay(5) }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError("timed out waiting for $what, state ${instance.state.value}")
        }
    }

    private fun registered() = registry.registrations(open).map { it.environmentId }

    @Test
    fun `handshake starts the instance registers its links and sends initialized`() = test {
        val p = instance()
        assertEquals(ProgramStart.Ready, p.ensureRunning(ProgramStartReason.Call))
        assertEquals(ProgramState.Running, p.state.value)
        assertEquals(listOf(7L), registered())
        val fake = processes.single()
        assertEquals(listOf("initialize", "initialized"), fake.methods())
        val initialized = fake.received[1] as RpcMessage.Notification
        assertEquals("registered", initialized.params.getJSONArray("registrations").getJSONObject(0).getString("status"))
    }

    @Test
    fun `a request goes through and the answer comes back`() = test {
        makeProcess = {
            FakeProgram { m ->
                if (m is RpcMessage.Request && m.method == "action/run") {
                    say("""{"jsonrpc":"2.0","id":${m.id},"result":{"message":"done"}}""")
                } else if (m is RpcMessage.Request && m.method == "initialize") {
                    say("""{"jsonrpc":"2.0","id":${m.id},"result":{"protocol":3}}""")
                }
            }
        }
        val p = instance()
        val call = p.call("action/run", JSONObject(), 2000) as ProgramCall.Answered
        assertEquals("done", ((call.result as RpcResult.Ok).result as JSONObject).getString("message"))
    }

    @Test
    fun `a wrong protocol or silence fails the handshake and cleans up`() = test {
        makeProcess = { good(protocol = 2) }
        val p = instance()
        assertEquals(ProgramStart.Failed, p.ensureRunning(ProgramStartReason.Call))
        assertEquals(ProgramEnd.HandshakeFailed, runs.single().end)
        assertTrue(processes.single().terminated)
        assertEquals(ProgramState.Stopped, p.state.value)

        runs.clear()
        makeProcess = { FakeProgram { } }
        assertEquals(ProgramStart.Failed, p.ensureRunning(ProgramStartReason.Call))
        assertEquals(ProgramEnd.HandshakeFailed, runs.single().end)
        assertEquals("fake stderr", runs.single().stderrTail)
    }

    @Test
    fun `an instance in use restarts with backoff and pauses after three crashes`() = test {
        val p = instance()
        p.ensureRunning(ProgramStartReason.Call)
        repeat(2) {
            processes.last().exit(1)
            awaitState(p, "backoff") { it is ProgramState.Backoff }
            assertTrue("links of the dead process are gone", registered().isEmpty())
            awaitState(p, "restart") { it == ProgramState.Running }
        }
        assertEquals(3, launches.get())
        processes.last().exit(1)
        awaitState(p, "paused") { it == ProgramState.Paused }
        assertEquals(ProgramStart.Paused, p.ensureRunning(ProgramStartReason.Call))
        assertEquals(3, launches.get())
        assertEquals(3, runs.count { it.end == ProgramEnd.Exited })
        assertEquals(ProgramStartReason.Restart, runs[1].reason)
    }

    @Test
    fun `a crash with nothing registered returns to stopped without restarting`() = test {
        makeProcess = { good(registrations = JSONArray()) }
        val p = instance()
        p.ensureRunning(ProgramStartReason.Call)
        processes.last().exit(2)
        awaitState(p, "stopped") { it == ProgramState.Stopped }
        delay(250)
        assertEquals(1, launches.get())
    }

    @Test
    fun `a person's restart clears the pause`() = test {
        makeProcess = { good(registrations = JSONArray()) }
        val p = instance(limits.copy(maxCrashesInWindow = 1))
        p.ensureRunning(ProgramStartReason.Call)
        processes.last().exit(1)
        awaitState(p, "paused") { it == ProgramState.Paused }
        assertEquals(ProgramStart.Ready, p.restart())
        assertEquals(ProgramState.Running, p.state.value)
    }

    @Test
    fun `an idle instance shuts down in order and removes its links`() = test {
        val p = instance(limits.copy(idleStopMs = 150))
        p.ensureRunning(ProgramStartReason.Call)
        awaitState(p, "idle stop") { it == ProgramState.Stopped }
        val fake = processes.single()
        assertEquals(listOf("initialize", "initialized", "shutdown", "exit"), fake.methods())
        assertTrue(fake.inputClosed)
        assertTrue(registered().isEmpty())
        assertEquals(ProgramEnd.Idle, runs.single().end)
        assertFalse(runs.single().end.isCrash)
    }

    @Test
    fun `an open page or a request in flight keeps the instance alive`() = test {
        val p = instance(limits.copy(idleStopMs = 150))
        p.ensureRunning(ProgramStartReason.Call)
        p.viewOpened()
        delay(500)
        assertEquals(ProgramState.Running, p.state.value)
        p.viewClosed()
        awaitState(p, "idle stop after page closed") { it == ProgramState.Stopped }
    }

    @Test
    fun `a program that ignores shutdown is killed after the grace`() = test {
        makeProcess = {
            FakeProgram { m ->
                if (m is RpcMessage.Request && m.method == "initialize") {
                    say("""{"jsonrpc":"2.0","id":${m.id},"result":{"protocol":3}}""")
                }
            }
        }
        val p = instance()
        p.ensureRunning(ProgramStartReason.Call); p.stop()
        assertTrue(processes.single().terminated)
        assertEquals(ProgramState.Stopped, p.state.value)
    }

    @Test
    fun `too many garbage lines count as a protocol error crash`() = test {
        val p = instance(limits)
        p.ensureRunning(ProgramStartReason.Call)
        repeat(5) { processes.last().say("%%% not json %%%") }
        awaitState(p, "crash") { it != ProgramState.Running }
        assertEquals(ProgramEnd.ProtocolError, runs.first().end)
    }

    @Test
    fun `consecutive unanswered host requests count as a hang`() = test {
        val p = instance(limits)
        p.ensureRunning(ProgramStartReason.Call)
        repeat(2) { assertEquals(ProgramCall.Answered(RpcResult.TimedOut), p.call("info/get", JSONObject(), 60)) }
        awaitState(p, "hang crash") { it != ProgramState.Running }
        assertEquals(ProgramEnd.Hung, runs.first().end)
    }

    @Test
    fun `an unavailable instance does not launch`() = test {
        blocked = ProgramUnavailableReason.RepairMode
        val p = instance()
        assertEquals(
            ProgramStart.Unavailable(ProgramUnavailableReason.RepairMode),
            p.ensureRunning(ProgramStartReason.Call),
        )
        assertEquals(0, launches.get())
        assertEquals(ProgramState.Unavailable(ProgramUnavailableReason.RepairMode), p.state.value)
    }

    @Test
    fun `a launcher that cannot start the program counts as a failed start`() = test {
        makeProcess = { null }
        val p = instance()
        assertEquals(ProgramStart.Failed, p.ensureRunning(ProgramStartReason.Call))
        assertEquals(ProgramEnd.LaunchFailed, runs.single().end)
    }

    @Test
    fun `registering beyond the declaration is refused in initialized`() = test {
        makeProcess = {
            good(
                JSONArray().put(
                    JSONObject().put("region", "session.open@1")
                        .put("behaviors", JSONArray().put("observe").put("cancel")),
                ),
            )
        }
        val p = instance()
        p.ensureRunning(ProgramStartReason.Call)
        val entry = (processes.single().received[1] as RpcMessage.Notification).params
            .getJSONArray("registrations").getJSONObject(0)
        assertEquals("refused", entry.getString("status"))
        assertEquals("beyond-declaration", entry.getString("reason"))
        assertTrue(registered().isEmpty())
    }

    @Test
    fun `a program cannot register for a region declared with a script`() = test {
        val p = instance(scriptRegion = { _, region -> region == open })
        p.ensureRunning(ProgramStartReason.Call)
        val entry = (processes.single().received[1] as RpcMessage.Notification).params
            .getJSONArray("registrations").getJSONObject(0)
        assertEquals("refused", entry.getString("status"))
        assertEquals("not-declared", entry.getString("reason"))
        assertTrue(registered().isEmpty())
    }
}
