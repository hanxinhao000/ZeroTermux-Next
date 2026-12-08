package dev.zerotermux.terminal

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The workspace's ended-state bookkeeping: a transport's exit marks its tab, closing clears it. */
class TerminalWorkspaceTest {

    private class FakeTransport(private val status: MutableStateFlow<Int?>) : TerminalTransport {
        override val output: Flow<ByteArray> = emptyFlow()
        override val exitStatus: StateFlow<Int?> = status
        override suspend fun write(bytes: ByteArray) = Unit
        override fun resize(columns: Int, rows: Int) = Unit
        override fun close() = Unit
    }

    private fun workspace() = TerminalWorkspace(
        CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        screenTextEnabled = { true },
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
    fun aSecondAttachKeepsTheFirstTransport() {
        val workspace = workspace()
        val first = FakeTransport(MutableStateFlow(null))
        workspace.attach("1", first)
        workspace.attach("1", FakeTransport(MutableStateFlow(0)))
        // The first transport never exits, so the session must not read as ended.
        assertFalse(workspace.isEnded("1"))
    }
}
