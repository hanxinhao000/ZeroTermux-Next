package dev.zerotermux.terminal

import dev.zerotermux.ai.AgentReply
import dev.zerotermux.ai.AgentStep
import dev.zerotermux.ai.AgentText
import dev.zerotermux.ai.AgentTurn
import dev.zerotermux.ai.AiApproval
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The agent loop against a fake transport and a fake screen: what it types, when it sends the
 * next request, when it interrupts, and how it reports a session that ended mid-task.
 */
class TerminalAgentTest {

    /** Records everything written; [screenText] is whatever the test last put on screen. */
    private class FakeTransport : TerminalTransport {
        val input = StringBuilder()
        val exit = MutableStateFlow<Int?>(null)
        override val output: Flow<ByteArray> = MutableSharedFlow()
        override val exitStatus: StateFlow<Int?> = exit
        override suspend fun write(bytes: ByteArray) {
            input.append(String(bytes, StandardCharsets.UTF_8))
        }
        override fun resize(columns: Int, rows: Int) {}
        override fun close() {}
    }

    private fun agent(
        transport: FakeTransport,
        screen: () -> String,
        alive: () -> Boolean = { true },
        stepTimeoutMs: Long = 300_000,
    ): Pair<TerminalAgent, CoroutineScope> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        // Same combination the workspace makes: the transport's exit status plus the app's link state.
        val agent = TerminalAgent(
            scope, transport, screen, { transport.exitStatus.value == null && alive() },
            typingDelayMs = 1, pollDelayMs = 10, watchDelayMs = 20, stepTimeoutMs = stepTimeoutMs,
        )
        return agent to scope
    }

    private fun await(timeoutMs: Long = 5_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }

    private fun markerOf(input: String, step: Int): String =
        Regex("__ZT_AI_END_${step}_[0-9a-z]+_").find(input)!!.value

    private fun finishedScreen(commandLine: String, outputLine: String, marker: String, code: Int = 0) =
        "user@host:~$ $commandLine\n$outputLine\n$marker$code\nuser@host:~$ "

    // region step sequencing ---------------------------------------------------

    @Test
    fun nextStepWaitsForTheCommandsEndMarker() = runBlocking {
        val transport = FakeTransport()
        var screen = ""
        val (agent, scope) = agent(transport, { screen })
        val replies = ArrayDeque(
            listOf(
                AgentReply.Run(AgentStep("echo one", AgentText.Literal("first"))),
                AgentReply.Run(AgentStep("echo two", AgentText.Literal("second"))),
                AgentReply.Finished(AgentText.Literal("done")),
            ),
        )
        val calls = mutableListOf<List<AgentTurn>>()
        agent.start("task", { _, history -> calls += history.toList(); replies.removeFirst() }, AiApproval.None)
        try {
            // The first command is typed with its marker suffix and entered. The suffix must
            // reach the shell as a bare `$?` — a `\$?` would print a literal `?` that zsh reads
            // as a glob and refuses with "no matches found".
            assertTrue(await { transport.input.contains("echo one") && transport.input.endsWith("\r") })
            val markerEarly = markerOf(transport.input.toString(), 1)
            assertTrue(transport.input.contains("${markerEarly}\$?"))
            assertFalse(transport.input.contains("\\\$?"))
            // No marker yet: the AI must not be asked for a second step.
            Thread.sleep(150)
            assertEquals(1, calls.size)

            val marker = markerOf(transport.input.toString(), 1)
            screen = finishedScreen("echo one; echo ${marker}\$?", "output one", marker)
            assertTrue(await { calls.size == 2 })
            val first = calls[1].single()
            assertEquals("echo one", first.step.command)
            assertTrue(first.output.any { it.contains("output one") })
            assertTrue(first.output.any { it.contains("[exit code: 0]") })
            assertTrue(first.output.none { it.contains("__ZT_AI_END") })

            // The second step gets its own marker; only its marker completes it.
            assertTrue(await { transport.input.contains("echo two") && transport.input.endsWith("\r") })
            val marker2 = markerOf(transport.input.toString(), 2)
            screen = finishedScreen("echo two; echo ${marker2}\$?", "output two", marker2, code = 1)
            assertTrue(await { calls.size == 3 })
            assertTrue(await { agent.state is AgentState.Finished })
            assertTrue(calls[2].last().output.any { it.contains("[exit code: 1]") })
            // Nothing was interrupted along the way.
            assertFalse(transport.input.contains(Char(3)))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun sessionExitStopsTheTaskAndReports() = runBlocking {
        val transport = FakeTransport()
        var screen = ""
        val (agent, scope) = agent(transport, { screen })
        val gate = CompletableDeferred<AgentReply>()
        var calls = 0
        agent.start(
            "task",
            next = { _, _ ->
                calls++
                if (calls == 1) AgentReply.Run(AgentStep("echo hi", AgentText.Literal("say hi")))
                else gate.await()
            },
            approval = AiApproval.None,
        )
        try {
            // The first command finishes; the second request is in flight when the session exits.
            assertTrue(await { transport.input.endsWith("\r") })
            val marker = markerOf(transport.input.toString(), 1)
            screen = finishedScreen("echo hi; echo ${marker}\$?", "hi", marker)
            assertTrue(await { calls == 2 })
            transport.exit.value = 0
            assertTrue(await { agent.state is AgentState.Ended })
            gate.complete(AgentReply.Finished(AgentText.Literal("done")))
            Thread.sleep(100)
            // The task reported the ended session, not a finish it never reached.
            assertEquals(AgentState.Ended, agent.state)
            assertEquals(2, calls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun droppedLinkStopsTheTaskAndReports() = runBlocking {
        val transport = FakeTransport()
        var screen = ""
        var alive = true
        val (agent, scope) = agent(transport, { screen }, { alive })
        agent.start(
            "task",
            next = { _, _ -> AgentReply.Run(AgentStep("sleep 100", AgentText.Literal("wait"))) },
            approval = AiApproval.None,
        )
        try {
            assertTrue(await { transport.input.endsWith("\r") })
            alive = false
            assertTrue(await { agent.state is AgentState.Ended })
        } finally {
            scope.cancel()
        }
    }

    // endregion

    // region interrupts --------------------------------------------------------

    @Test
    fun stopWhileAskingSendsNoInterrupt() = runBlocking {
        val transport = FakeTransport()
        var screen = ""
        val (agent, scope) = agent(transport, { screen })
        agent.start(
            "task",
            next = { _, _ -> AgentReply.Run(AgentStep("echo hi", AgentText.Literal("say hi"))) },
            approval = AiApproval.Every,
        )
        try {
            assertTrue(await { agent.state is AgentState.Asking })
            agent.stop()
            assertEquals(AgentState.Stopped, agent.state)
            // Nothing was typed and nothing runs: an idle prompt gets no ^C.
            assertFalse(transport.input.contains(Char(3)))
            assertFalse(transport.input.contains("echo hi"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun stopWhileACommandRunsInterruptsIt() = runBlocking {
        val transport = FakeTransport()
        var screen = ""
        val (agent, scope) = agent(transport, { screen })
        agent.start(
            "task",
            next = { _, _ -> AgentReply.Run(AgentStep("sleep 100", AgentText.Literal("wait"))) },
            approval = AiApproval.None,
        )
        try {
            assertTrue(await { transport.input.endsWith("\r") })
            agent.stop()
            assertEquals(AgentState.Stopped, agent.state)
            assertTrue(await { transport.input.contains(Char(3)) })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aCommandThatNeverEndsIsInterruptedAndReported() = runBlocking {
        val transport = FakeTransport()
        var screen = ""
        val (agent, scope) = agent(transport, { screen }, stepTimeoutMs = 120)
        val replies = ArrayDeque(
            listOf(
                AgentReply.Run(AgentStep("sleep 100", AgentText.Literal("wait"))),
                AgentReply.Finished(AgentText.Literal("gave up")),
            ),
        )
        val calls = mutableListOf<List<AgentTurn>>()
        agent.start("task", { _, history -> calls += history.toList(); replies.removeFirst() }, AiApproval.None)
        try {
            assertTrue(await { agent.state is AgentState.Finished })
            assertTrue(transport.input.contains(Char(3)))
            val timedOut = calls[1].single()
            assertTrue(timedOut.output.any { it.contains("interrupted") })
        } finally {
            scope.cancel()
        }
    }

    // endregion

    // region output extraction -------------------------------------------------

    @Test
    fun markerLineBecomesTheExitStatus() {
        val before = "user@host:~$ echo hi; echo __ZT_AI_END_1_x_\$?\n"
        val after = before + "hi there\n__ZT_AI_END_1_x_0\nuser@host:~$ "
        val out = agentStepOutputLines(before, after, "echo hi", "__ZT_AI_END_1_x_")
        assertTrue(out.contains("hi there"))
        assertTrue(out.contains("[exit code: 0]"))
        assertTrue(out.none { it.contains("__ZT_AI_END") })
    }

    @Test
    fun wrappedMarkerSuffixIsNotOutput() {
        val before = "user@host:~$ echo hi; echo __ZT_AI_END_1_x_\$?\n"
        val after = before + "out\n; echo __ZT_AI_END_1_x_\$?\n__ZT_AI_END_1_x_130\nuser@host:~$ "
        val out = agentStepOutputLines(before, after, "echo hi", "__ZT_AI_END_1_x_")
        assertTrue(out.contains("out"))
        assertTrue(out.contains("[exit code: 130]"))
        assertEquals(3, out.size)
    }

    @Test
    fun markerSplitAcrossWrappedRowsIsNotOutput() {
        // A long command wraps the typed `echo <marker>$?` over several rows; the pieces —
        // one holding marker text, one ending in the literal `$?` — are not command output.
        val marker = "__ZT_AI_END_1_abc123_"
        val before = "u@h:~$ looooooong; echo __ZT\n_AI_END_1_abc\nc123_\$?\n"
        val after = before + "ok\n$marker" + "0\nu@h:~$ "
        val out = agentStepOutputLines(before, after, "looooooong", marker)
        assertTrue(out.contains("ok"))
        assertTrue(out.contains("[exit code: 0]"))
        assertEquals(3, out.size)
    }

    // endregion
}
