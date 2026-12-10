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
    /** Read when a session's runtime is created: the scrollback length new sessions get. */
    private val scrollbackLines: () -> Int,
) {
    private val transports = mutableStateMapOf<String, OrderedTransport>()
    private val runtimes = mutableMapOf<String, TerminalRuntime>()
    private val agents = mutableStateMapOf<String, TerminalAgent>()
    /** Sessions whose process already exited; the tab shows them ended until closed. */
    private val ended = mutableStateMapOf<String, Boolean>()
    private val exitJobs = mutableMapOf<String, Job>()

    /**
     * Gives [key] its byte stream. A repeat attach of the same transport keeps the screen
     * and writer; a new process needs a fresh screen, exit watch and ordered write path.
     */
    fun attach(key: String, transport: TerminalTransport) {
        if (transports[key]?.delegate === transport) return
        agents[key]?.endSession()
        closeTransport(key)
        val ordered = orderedTransport(transport, scope)
        transports[key] = ordered
        // A real process reports its exit once; mock transports simply never do.
        exitJobs[key] = scope.launch {
            ordered.exitStatus.first { it != null }
            ended[key] = true
            agents[key]?.endSession()
        }
    }

    /** A mock shell belongs to the workspace and only needs creating on the first attach. */
    fun attachInitial(key: String, create: () -> TerminalTransport) {
        if (key !in transports) attach(key, create())
    }

    /** Whether the session's process already exited; snapshot state, safe to read in composition. */
    fun isEnded(key: String): Boolean = ended[key] == true

    internal fun transport(key: String): OrderedTransport? = transports[key]

    /**
     * The session's runtime for the surface to draw, created on first use; null until [attach]
     * ran for [key]. Reading it in composition is safe: the maps only change when sessions do.
     */
    fun runtime(key: String): TerminalRuntime? {
        val transport = transport(key) ?: return null
        return runtimes.getOrPut(key) {
            TerminalRuntime(transport, scope, screenTextEnabled, cursorBlinkEnabled, scrollbackLines()).also { it.start() }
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
        val transport = transport(key) ?: return
        val agent = agents[key]?.takeIf { it.transport === transport } ?:
            TerminalAgent(
                scope,
                transport,
                { runtimes[key]?.readScreen().orEmpty() },
                { transport.exitStatus.value == null && linkAlive(key) },
            ).also { agents[key] = it }
        agent.start(task, next, approval)
    }

    /** Closing a session stops its AI and releases its runtime and transport. */
    fun close(key: String) {
        agents.remove(key)?.stop()
        closeTransport(key)
    }

    private fun closeTransport(key: String) {
        exitJobs.remove(key)?.cancel()
        ended.remove(key)
        val transport = transports.remove(key)
        val runtime = runtimes.remove(key)
        if (runtime != null) runtime.close() else transport?.close()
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
        transports.values.forEach { it.discard() }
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
