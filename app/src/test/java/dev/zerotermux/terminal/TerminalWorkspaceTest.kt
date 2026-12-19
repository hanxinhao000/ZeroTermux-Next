package dev.zerotermux.terminal

import dev.zerotermux.ai.AiApproval
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.ssh.SshPreviewSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** The workspace's ended-state bookkeeping: a transport's exit marks its tab, closing clears it. */
class TerminalWorkspaceTest {

    // Records everything written; with no runtime attached the screen stays empty, so the
    // agent's startup probe is the only input a task ever sends here.
    private class FakeTransport(
        private val status: MutableStateFlow<Int?>,
        override val output: Flow<ByteArray> = emptyFlow(),
    ) : TerminalTransport {
        // The agent types from its own coroutine while the test thread reads.
        val writes = CopyOnWriteArrayList<String>()
        var closes = 0
        override val exitStatus: StateFlow<Int?> = status
        override suspend fun write(bytes: ByteArray) {
            writes += bytes.decodeToString()
        }
        override fun resize(size: TerminalSize) = Unit
        override fun close() {
            closes++
        }
    }

    private fun workspace() = TerminalWorkspace(
        CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        screenTextEnabled = { true },
        cursorBlinkEnabled = { true },
        scrollbackLines = { 1000 },
    )

    @Test
    fun runningTransportIsNotEnded() {
        val workspace = workspace()
        workspace.attach("1", FakeTransport(MutableStateFlow(null)))
        assertFalse(workspace.isEnded("1"))
    }

    @Test
    fun exitedTransportMarksTheSessionEnded() {
        val workspace = workspace()
        val status = MutableStateFlow<Int?>(null)
        workspace.attach("1", FakeTransport(status))
        status.value = 0
        assertTrue(workspace.isEnded("1"))
    }

    @Test
    fun transportThatAlreadyExitedIsEndedOnAttach() {
        val workspace = workspace()
        workspace.attach("1", FakeTransport(MutableStateFlow(1)))
        assertTrue(workspace.isEnded("1"))
    }

    @Test
    fun closingClearsTheEndedMark() {
        val workspace = workspace()
        workspace.attach("1", FakeTransport(MutableStateFlow(0)))
        assertTrue(workspace.isEnded("1"))
        workspace.close("1")
        assertFalse(workspace.isEnded("1"))
    }

    @Test
    fun attachingTheSameTransportKeepsItsWriter() {
        val workspace = workspace()
        val first = FakeTransport(MutableStateFlow(null))
        workspace.attach("1", first)
        val writer = workspace.transport("1")
        workspace.attach("1", first)
        assertSame(writer, workspace.transport("1"))
        assertEquals(0, first.closes)
    }

    @Test
    fun replacingAnExitedTransportRestoresInputAndOutput() = runBlocking {
        val workspace = workspace()
        val first = FakeTransport(MutableStateFlow(0), flowOf("old".encodeToByteArray()))
        val second = FakeTransport(MutableStateFlow(null), flowOf("ok".encodeToByteArray()))
        workspace.attach("1", first)
        assertTrue(workspace.isEnded("1"))

        workspace.attach("1", second)
        val current = checkNotNull(workspace.transport("1"))
        current.write("echo ok".encodeToByteArray())
        assertEquals(listOf("echo ok"), second.writes)
        assertEquals("ok", current.output.first().decodeToString())
        assertTrue(first.writes.isEmpty())
        assertEquals(1, first.closes)
        assertFalse(workspace.isEnded("1"))
    }

    @Test
    fun anOldExitCannotMarkTheReplacementEnded() {
        val workspace = workspace()
        val oldStatus = MutableStateFlow<Int?>(null)
        val newStatus = MutableStateFlow<Int?>(null)
        workspace.attach("1", FakeTransport(oldStatus))
        workspace.attach("1", FakeTransport(newStatus))

        oldStatus.value = 0
        assertFalse(workspace.isEnded("1"))
        newStatus.value = 0
        assertTrue(workspace.isEnded("1"))
    }

    @Test
    fun replacingTheTransportEndsItsAiTaskAndAllowsANewTask() {
        val workspace = workspace()
        val first = FakeTransport(MutableStateFlow(null))
        val second = FakeTransport(MutableStateFlow(null))
        workspace.attach("1", first)
        workspace.start("1", "old task", { _, _ -> awaitCancellation() }, AiApproval.Every)
        val oldAgent = checkNotNull(workspace.existingAgent("1"))
        assertTrue(oldAgent.active)
        // The startup probe is the only input the task sends before the AI answers; wait for
        // it to finish typing so the assertions below see a settled state.
        awaitWritten(first) { it.startsWith("echo __ZT_AI_PROBE_") && it.endsWith("\r") }

        workspace.attach("1", second)
        assertEquals(AgentState.Ended, workspace.existingAgent("1")?.state)
        // The ended task typed nothing beyond its probe, and the replacement saw nothing.
        assertTrue(first.writes.joinToString("").startsWith("echo __ZT_AI_PROBE_"))
        assertTrue(second.writes.isEmpty())

        workspace.start("1", "new task", { _, _ -> awaitCancellation() }, AiApproval.Every)
        val newAgent = checkNotNull(workspace.existingAgent("1"))
        assertSame(workspace.transport("1"), newAgent.transport)
        assertTrue(newAgent.active)
        workspace.close("1")
    }

    /** Input links that would drop everything, and count what reached them. */
    private class DroppingLinks : SessionStreamLinks {
        val seen = CopyOnWriteArrayList<String>()
        override val budgets = dev.zerotermux.plugins.region.StreamBudgets()
        override fun linked(direction: dev.zerotermux.plugins.region.SessionStreamDirection) = true
        override suspend fun rewrite(
            direction: dev.zerotermux.plugins.region.SessionStreamDirection,
            bytes: ByteArray,
            origin: dev.zerotermux.plugins.region.RegionCallOrigin,
        ): dev.zerotermux.plugins.region.StreamRewrite {
            seen += bytes.decodeToString()
            return dev.zerotermux.plugins.region.StreamRewrite.Cancelled("dropper")
        }
        override fun fellBehind(direction: dev.zerotermux.plugins.region.SessionStreamDirection) = Unit
    }

    @Test
    fun theAiTypesPastEveryInputLink() {
        val links = DroppingLinks()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val workspace = TerminalWorkspace(
            scope,
            screenTextEnabled = { true },
            cursorBlinkEnabled = { true },
            scrollbackLines = { 1000 },
            streams = { SessionStreams(links, scope) },
        )
        val transport = FakeTransport(MutableStateFlow(null))
        workspace.attach("1", transport)
        workspace.start("1", "task", { _, _ -> awaitCancellation() }, AiApproval.Every)
        // Plan E3: what the AI sends after its confirmation reaches the session as it was.
        awaitWritten(transport) { it.startsWith("echo __ZT_AI_PROBE_") && it.endsWith("\r") }
        assertTrue(links.seen.isEmpty())
        workspace.close("1")
    }

    private fun terminal(id: Long) = TerminalSession(
        id = id,
        environmentId = 1,
        number = id.toInt(),
        directory = "/",
        lastCommand = null,
        lastActiveAt = 0,
    )

    private fun sshSession(id: String) = SshPreviewSession(id, "host", 1)

    /** Polls [FakeTransport.writes] until [predicate] holds; the agent types asynchronously. */
    private fun awaitWritten(transport: FakeTransport, predicate: (String) -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (System.nanoTime() < deadline) {
            val written = transport.writes.joinToString("")
            if (predicate(written)) return
            Thread.sleep(5)
        }
        throw AssertionError("writes never satisfied the wait: ${transport.writes.joinToString("")}")
    }

    @Test
    fun workspaceKeysCoverTerminalAndSshSessions() {
        val keys = workspaceSessionKeys(
            terminals = listOf(terminal(1), terminal(2)),
            sshSessions = listOf(sshSession("ssh-a"), sshSession("ssh-b")),
        )
        assertEquals(setOf("1", "2", "ssh-a", "ssh-b"), keys)
    }

    @Test
    fun workspaceKeysAreEmptyWhenNoSessionIsOpen() {
        assertEquals(emptySet<String>(), workspaceSessionKeys(emptyList(), emptyList()))
    }
}
