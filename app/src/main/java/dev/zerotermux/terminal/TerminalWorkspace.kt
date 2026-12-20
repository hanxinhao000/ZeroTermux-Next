package dev.zerotermux.terminal

import androidx.compose.runtime.mutableStateMapOf
import dev.zerotermux.ai.AgentReply
import dev.zerotermux.ai.AgentTurn
import dev.zerotermux.ai.AiApproval
import dev.zerotermux.ai.AiChatOps
import dev.zerotermux.ai.AiChatState
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.plugins.PluginTerminalColors
import dev.zerotermux.ssh.SshPreviewSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    /**
     * The compaction backend handed to each session's agent; null disables compression.
     */
    private val chatOps: AiChatOps? = null,
    /** Test hook to supply screen text without instantiating Android's [TerminalEmulator]. */
    private val readScreen: ((key: String) -> String)? = null,
    /** The plugin stream links of a local session, read when its runtime is created; null for the rest. */
    private val streams: (key: String) -> SessionStreams? = { null },
    /**
     * What a Termux environment's files say about a session's view, read from disk on each call;
     * null for sessions of every other environment. Called off the main thread when a runtime
     * is prepared and from [reloadTermuxViews].
     */
    private val termuxView: (key: String) -> TermuxSessionView? = { null },
) {
    private val transports = mutableStateMapOf<String, OrderedTransport>()
    private val runtimes = mutableMapOf<String, TerminalRuntime>()
    private val agents = mutableStateMapOf<String, TerminalAgent>()
    /** Sessions whose process already exited; the tab shows them ended until closed. */
    private val ended = mutableStateMapOf<String, Boolean>()
    private val exitJobs = mutableMapOf<String, Job>()

    /** The last read of each Termux session's files, for the page to follow; sessions of other environments have none. */
    private val termuxViews = mutableStateMapOf<String, TermuxSessionView>()

    /** The Termux files' view of [key], or null when it is not a Termux session. Snapshot state. */
    fun termuxViewOf(key: String): TermuxSessionView? = termuxViews[key]

    /**
     * Reads every open session's Termux files again, the reload of `termux-reload-settings`: the
     * palette, cursor, margins, bell, font and the rest follow at once; the scrollback length
     * stays what the session started with.
     */
    suspend fun reloadTermuxViews() {
        val keys = runtimes.keys.toList()
        val fresh = withContext(Dispatchers.IO) { keys.associateWith(termuxView) }
        for ((key, view) in fresh) {
            if (view == null) termuxViews.remove(key) else termuxViews[key] = view
            runtimes[key]?.applyTermuxView(view)
        }
    }

    /** What sessions are drawn with; new runtimes start with it. */
    private var rendering = TerminalRendering()

    /**
     * Gives [key] its byte stream. A repeat attach of the same transport keeps the screen
     * and writer; a new process needs a fresh screen, exit watch and ordered write path.
     */
    fun attach(key: String, transport: TerminalTransport) {
        if (transports[key]?.delegate === transport) return
        install(key, OrderedTransport(transport, scope))
    }

    /**
     * [attach] with the session's runtime built ahead of the surface. Creating the emulator in
     * the terminal page's first composition held up its entrance; built on a background thread
     * here and published with the transport, the page finds it ready. [colors] is the palette
     * the first frame must already use.
     */
    suspend fun attachWithRuntime(key: String, transport: TerminalTransport, colors: PluginTerminalColors) {
        if (transports[key]?.delegate === transport) return
        val ordered = OrderedTransport(transport, scope)
        // Not cancellable, so a cancelled caller still gets the runtime back to release it.
        val runtime = withContext(NonCancellable + Dispatchers.Default) {
            val view = termuxView(key)
            TerminalRuntime(
                ordered, scope, screenTextEnabled, cursorBlinkEnabled,
                TermuxViewRules.scrollback(view?.properties, scrollbackLines()), colors, streams(key), view,
            ).also { view?.let { v -> termuxViews[key] = v } }
        }
        // The caller was cancelled, or another attach of this transport landed meanwhile. Only the
        // wrappers go: closing them would end the process the live attach is using.
        if (!currentCoroutineContext().isActive || transports[key]?.delegate === transport) {
            runtime.release()
            ordered.discard()
            currentCoroutineContext().ensureActive()
            return
        }
        install(key, ordered)
        runtime.rendering = rendering
        runtimes[key] = runtime
        runtime.start()
    }

    private fun install(key: String, ordered: OrderedTransport) {
        agents[key]?.endSession()
        closeTransport(key)
        transports[key] = ordered
        // A real process reports its exit once.
        exitJobs[key] = scope.launch {
            ordered.exitStatus.first { it != null }
            ended[key] = true
            agents[key]?.endSession()
        }
    }

    /** Whether the session's process already exited; snapshot state, safe to read in composition. */
    fun isEnded(key: String): Boolean = ended[key] == true

    internal fun transport(key: String): OrderedTransport? = transports[key]

    /**
     * The session's runtime for the surface to draw, created on first use; null until [attach]
     * ran for [key]. Reading it in composition is safe: the maps only change when sessions do.
     */
    fun runtime(
        key: String,
        initialColors: PluginTerminalColors = BuiltInSchemes.Dark,
    ): TerminalRuntime? {
        val transport = transport(key) ?: return null
        return runtimes.getOrPut(key) {
            val view = termuxViews[key] ?: termuxView(key)?.also { termuxViews[key] = it }
            TerminalRuntime(
                transport, scope, screenTextEnabled, cursorBlinkEnabled,
                TermuxViewRules.scrollback(view?.properties, scrollbackLines()), initialColors, streams(key), view,
            ).also {
                it.rendering = rendering
                it.start()
            }
        }
    }

    /**
     * Re-points every live emulator's cursor-blink mode at the preference — the settings
     * toggle's one-shot write, since running sessions keep their emulator across it.
     */
    fun applyCursorBlink() {
        runtimes.values.forEach { it.applyCursorBlink() }
    }

    /** Draws every open session, and the ones opened later, with [rendering]. Main thread. */
    fun applyRendering(rendering: TerminalRendering) {
        this.rendering = rendering
        runtimes.values.forEach { it.rendering = rendering }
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
                { readScreen?.invoke(key) ?: runtimes[key]?.readScreen().orEmpty() },
                { transport.exitStatus.value == null && linkAlive(key) },
                chatOps = chatOps,
            ).also { agents[key] = it }
        agent.start(task, next, approval)
    }

    /** [key]'s conversation as the chat UI sees it; null before its first task. */
    fun chatState(key: String): StateFlow<AiChatState>? = agents[key]?.chatState

    /** Asks [key]'s assistant to compress its conversation now, or when the current step ends. */
    fun requestCompaction(key: String) {
        agents[key]?.requestCompaction()
    }

    /** Switches [key]'s conversation to [model] from the next request on; settings stay untouched. */
    fun switchModel(key: String, model: String) {
        agents[key]?.switchModel(model)
    }

    /** Closing a session stops its AI and releases its runtime and transport. */
    fun close(key: String) {
        agents.remove(key)?.stop()
        closeTransport(key)
    }

    private fun closeTransport(key: String) {
        exitJobs.remove(key)?.cancel()
        ended.remove(key)
        termuxViews.remove(key)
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
        termuxViews.clear()
        transports.values.forEach { it.discard() }
        transports.clear()
        exitJobs.values.forEach { it.cancel() }
        exitJobs.clear()
        ended.clear()
    }
}

/**
 * Every key a live session answers to in the workspace: local terminal sessions by id and
 * SSH sessions by their own id space.
 */
internal fun workspaceSessionKeys(
    terminals: List<TerminalSession>,
    sshSessions: List<SshPreviewSession>,
): Set<String> =
    terminals.mapTo(mutableSetOf()) { it.id.toString() } +
        sshSessions.mapTo(mutableSetOf()) { it.id }
