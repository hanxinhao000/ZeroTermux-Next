package dev.zerotermux.terminal

import androidx.compose.runtime.mutableStateMapOf
import dev.zerotermux.ai.AgentReply
import dev.zerotermux.ai.AgentTurn
import dev.zerotermux.ai.AiApproval
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.ssh.SshPreviewSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * What each terminal session keeps while it is open: its transport, the termlib runtime drawing
 * it, and its AI. Held by the view model, not the terminal page, so rotating the screen or
 * leaving the page keeps a running task and a live screen. Agents are created by [start], never
 * while composing, so a session that never ran a task holds none.
 */
internal class TerminalWorkspace(
    private val scope: CoroutineScope,
    /** Forwarded to each runtime: the screen text model is only parsed while the assistant is on. */
    private val screenTextEnabled: () -> Boolean,
    /** Forwarded to each runtime: the cursor-blink preference the output filter and resets follow. */
    private val cursorBlinkEnabled: () -> Boolean,
) {
    private val transports = mutableStateMapOf<String, OrderedTransport>()
    private val runtimes = mutableMapOf<String, TerminalRuntime>()
    private val agents = mutableStateMapOf<String, TerminalAgent>()
    /** Sessions whose process already exited; the tab shows them ended until closed. */
    private val ended = mutableStateMapOf<String, Boolean>()
    private val exitJobs = mutableMapOf<String, Job>()

    /**
     * Gives [key] its byte stream; the first attach wins so a repeated sync keeps the live
     * session. The stored transport is an [OrderedTransport], so the runtime's typed input
     * and the agent's commands share the one ordered write path into the real transport.
     */
    fun attach(key: String, transport: TerminalTransport) {
        val ordered = orderedTransport(transport, scope)
        if (transports.putIfAbsent(key, ordered) != null) {
            ordered.discard()
            return
        }
        // A real process reports its exit once; mock transports simply never do.
        exitJobs[key] = scope.launch {
            ordered.exitStatus.first { it != null }
            ended[key] = true
        }
    }

    /** Whether the session's process already exited; snapshot state, safe to read in composition. */
    fun isEnded(key: String): Boolean = ended[key] == true

    /**
     * The session's runtime for the surface to draw, created on first use; null until [attach]
     * ran for [key]. Reading it in composition is safe: the maps only change when sessions do.
     */
    fun runtime(key: String): TerminalRuntime? {
        val transport = transports[key] ?: return null
        return runtimes.getOrPut(key) {
            TerminalRuntime(transport, scope, screenTextEnabled, cursorBlinkEnabled).also { it.start() }
        }
    }

    /**
     * Re-points every live emulator's cursor-blink mode at the preference — the settings
     * toggle's one-shot write, since running sessions keep their emulator across it.
     */
    fun applyCursorBlink() {
        runtimes.values.forEach { it.applyCursorBlink() }
    }

    /** The session's agent, or null before its first task; reading it creates nothing. */
    fun existingAgent(key: String): TerminalAgent? = agents[key]

    /** Whether [key]'s AI is operating its session, without creating an agent for it. */
    fun agentActive(key: String): Boolean = agents[key]?.active == true

    /** Sessions whose AI waits for the person's answer; read in composition so badges follow it. */
    val asking: Set<String>
        get() = agents.filterValues { it.state is AgentState.Asking }.keys

    /**
     * Whether [key]'s session can still carry what the AI types. The transport's own exit status
     * covers a finished process; the app layer reports link state here for sessions whose shell
     * lives behind a connection, like SSH.
     */
    var linkAlive: (key: String) -> Boolean = { true }

    /** Starts [key]'s task, creating its agent first if the session has none yet. */
    fun start(
        key: String,
        task: String,
        next: suspend (task: String, history: List<AgentTurn>) -> AgentReply,
        approval: AiApproval,
    ) {
        val transport = transports[key] ?: return
        agents.getOrPut(key) {
            TerminalAgent(
                scope,
                transport,
                { runtimes[key]?.readScreen().orEmpty() },
                { transport.exitStatus.value == null && linkAlive(key) },
            )
        }.start(task, next, approval)
    }

    /** Closing a session stops its AI and releases its runtime and transport. */
    fun close(key: String) {
        agents.remove(key)?.stop()
        runtimes.remove(key)?.close()
        // A session attached but never rendered has no runtime to close the transport;
        // the wrapper's writer must still stop so it cannot outlive the session.
        transports.remove(key)?.close()
        exitJobs.remove(key)?.cancel()
        ended.remove(key)
    }

    /** The assistant was switched off: every task still running or waiting ends without a "stopped" mark. */
    fun stopAll() {
        agents.values.forEach { it.stopQuietly() }
    }

    /** Keeps only the sessions in [keys]; a session that is gone stops its AI and drops what it kept. */
    fun retain(keys: Set<String>) {
        (agents.keys + runtimes.keys + transports.keys).filterNot(keys::contains).forEach(::close)
    }

    /**
     * The view model is going away for good: agents and runtimes release what they held, but the
     * transports stay open — sessions live in process-level hosts and a new workspace re-attaches
     * them, so nothing here may end a session that is still supposed to run.
     */
    fun releaseAll() {
        agents.values.forEach { it.stopQuietly() }
        agents.clear()
        runtimes.values.forEach { it.release() }
        runtimes.clear()
        transports.clear()
        exitJobs.values.forEach { it.cancel() }
        exitJobs.clear()
        ended.clear()
    }
}

/**
 * Every key a live session answers to in the workspace: local terminal sessions by id, the
 * inactive backend's dormant sessions — their processes outlive a mock-data switch, so their
 * entries must too — and SSH sessions by their own id space.
 */
internal fun workspaceSessionKeys(
    terminals: List<TerminalSession>,
    dormant: List<TerminalSession>,
    sshSessions: List<SshPreviewSession>,
): Set<String> =
    terminals.mapTo(mutableSetOf()) { it.id.toString() } +
        dormant.mapTo(mutableSetOf()) { it.id.toString() } +
        sshSessions.mapTo(mutableSetOf()) { it.id }
