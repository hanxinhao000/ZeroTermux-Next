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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** The workspace's ended-state bookkeeping: a transport's exit marks its tab, closing clears it. */
class TerminalWorkspaceTest {

    private class FakeTransport(
        private val status: MutableStateFlow<Int?>,
        override val output: Flow<ByteArray> = emptyFlow(),
    ) : TerminalTransport {
        val writes = mutableListOf<String>()
        var closes = 0
        override val exitStatus: StateFlow<Int?> = status
        override suspend fun write(bytes: ByteArray) {
            writes += bytes.decodeToString()
        }
        override fun resize(columns: Int, rows: Int) = Unit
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
        var cancelled = false
        workspace.start("1", "old task", { _, _ ->
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        }, AiApproval.Every)
        val oldAgent = checkNotNull(workspace.existingAgent("1"))
        assertTrue(oldAgent.active)

        workspace.attach("1", second)
        assertTrue(cancelled)
        assertEquals(AgentState.Ended, workspace.existingAgent("1")?.state)
        assertTrue(first.writes.isEmpty())
        assertTrue(second.writes.isEmpty())

        workspace.start("1", "new task", { _, _ -> awaitCancellation() }, AiApproval.Every)
        val newAgent = checkNotNull(workspace.existingAgent("1"))
        assertSame(workspace.transport("1"), newAgent.transport)
        assertTrue(newAgent.active)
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

    @Test
    fun workspaceKeysCoverActiveDormantAndSshSessions() {
        val keys = workspaceSessionKeys(
            terminals = listOf(terminal(1), terminal(2)),
            dormant = listOf(terminal(9)),
            sshSessions = listOf(sshSession("ssh-a"), sshSession("ssh-b")),
        )
        assertEquals(setOf("1", "2", "9", "ssh-a", "ssh-b"), keys)
    }

    @Test
    fun workspaceKeysAreEmptyWhenNoSessionIsOpen() {
        assertEquals(emptySet<String>(), workspaceSessionKeys(emptyList(), emptyList(), emptyList()))
    }
}
