package io.zerotermux.next.terminal

import androidx.compose.runtime.mutableStateMapOf
import io.zerotermux.next.ai.AgentReply
import io.zerotermux.next.ai.AgentTurn
import io.zerotermux.next.ai.AiApproval
import kotlinx.coroutines.CoroutineScope

/**
 * What each terminal session keeps while it is open: its command line and its AI. Held by the view
 * model, not the terminal page, so rotating the screen or leaving the page keeps a running task.
 * Agents are created by [start], never while composing, so a session that never ran a task holds none.
 */
internal class TerminalWorkspace(private val scope: CoroutineScope) {
    private val inputs = mutableMapOf<String, TerminalInput>()
    private val agents = mutableStateMapOf<String, TerminalAgent>()

    fun input(key: String): TerminalInput = inputs.getOrPut(key) { TerminalInput() }

    /** The session's agent, or null before its first task; reading it creates nothing. */
    fun existingAgent(key: String): TerminalAgent? = agents[key]

    /** Whether [key]'s AI is operating its session, without creating an agent for it. */
    fun agentActive(key: String): Boolean = agents[key]?.active == true

    /** Sessions whose AI waits for the person's answer; read in composition so badges follow it. */
    val asking: Set<String>
        get() = agents.filterValues { it.state is AgentState.Asking }.keys

    /** Starts [key]'s task, creating its agent first if the session has none yet. */
    fun start(
        key: String,
        task: String,
        next: suspend (task: String, history: List<AgentTurn>) -> AgentReply,
        approval: AiApproval,
    ) {
        agent(key).start(task, next, approval)
    }

    private fun agent(key: String): TerminalAgent = agents.getOrPut(key) { TerminalAgent(scope, input(key)) }

    /** Closing a session stops its AI and drops what the session kept. */
    fun close(key: String) {
        agents.remove(key)?.stop()
        inputs.remove(key)
    }

    /** The assistant was switched off: every task still running or waiting ends without a "stopped" mark. */
    fun stopAll() {
        agents.values.forEach { it.stopQuietly() }
    }

    /** Keeps only the sessions in [keys]; a session that is gone stops its AI and drops what it kept. */
    fun retain(keys: Set<String>) {
        (agents.keys + inputs.keys).filterNot(keys::contains).forEach(::close)
    }
}
