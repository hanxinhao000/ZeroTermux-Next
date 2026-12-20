package dev.zerotermux.terminal

import android.util.Log
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.zerotermux.ai.AgentReply
import dev.zerotermux.ai.AgentReplyMeta
import dev.zerotermux.ai.AgentStep
import dev.zerotermux.ai.AgentText
import dev.zerotermux.ai.AgentTurn
import dev.zerotermux.ai.AiApproval
import dev.zerotermux.ai.AiChatOps
import dev.zerotermux.ai.AiChatState
import dev.zerotermux.ai.AiChatStatus
import dev.zerotermux.ai.AiFailure
import dev.zerotermux.ai.AiSummary
import dev.zerotermux.ai.AiUsage
import dev.zerotermux.ai.lastModelSwitch
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull

internal sealed interface AgentState {
    data object Idle : AgentState
    /** Working out the next step ([step] null) or running [step]. */
    data class Working(val task: String, val step: AgentStep?) : AgentState
    data class Asking(val task: String, val step: AgentStep) : AgentState
    data class Finished(val summary: AgentText) : AgentState
    data class Failed(val failure: AiFailure) : AgentState
    data object Stopped : AgentState
    /** The session ended or its link dropped while the task ran; it did not finish. */
    data object Ended : AgentState
    /**
     * A program holds the terminal's foreground instead of a shell prompt, so the task
     * never started; only the startup probe reached it.
     */
    data object NotAtPrompt : AgentState
}

/**
 * Lets the AI chat inside one terminal session: it keeps the session's conversation as
 * [AgentTurn] entries — what the person asked, what the AI said and called, each command's
 * result — and asks the backend ([next], the app's `aiClient`) for the next reply with all of
 * it. A reply's `run_command` calls are confirmed under [AiApproval], typed and entered on the
 * session's transport, and their output read back off the screen becomes the tool result the
 * next request carries; the loop continues until the AI just talks (the turn ends) or the
 * person stops it. On a real session a command only counts as done once its own end marker
 * comes back on screen — there is no exit status on a terminal — and a session that ends or
 * drops its link stops the task at once instead of typing into the void. Before the first
 * step a probe command proves the session sits at a shell prompt; a program holding the
 * foreground ends the task as [AgentState.NotAtPrompt] rather than receiving the AI's
 * commands. While a command is being typed or run, the person's own input is paused; between
 * turns the terminal is theirs again. The conversation lives only here, in memory, and dies
 * with the session.
 *
 * [chatOps] is the compaction backend: when the reported context use reaches 95% of the
 * model's limit — or [requestCompaction] is called — the entries before a safe boundary are
 * summarized into a [AgentTurn.Compacted] marker and later requests send the summary plus
 * the entries after it. [switchModel] changes the model from the next request on by appending
 * a [AgentTurn.ModelSwitched] entry; the settings default stays untouched.
 */
@Stable
internal class TerminalAgent(
    private val scope: CoroutineScope,
    val transport: TerminalTransport,
    private val screenText: () -> String,
    /**
     * False once the session cannot take the AI's input any more: its process exited, or — for
     * a session behind a connection like SSH — the link dropped. The workspace combines the
     * transport's own exit status with the app's link state.
     */
    private val sessionAlive: () -> Boolean,
    /** The compaction backend; null disables both manual and automatic compression. */
    private val chatOps: AiChatOps? = null,
    private val typingDelayMs: Long = AI_TYPING_MS,
    private val pollDelayMs: Long = OUTPUT_POLL_MS,
    private val watchDelayMs: Long = SESSION_WATCH_MS,
    private val stepTimeoutMs: Long = STEP_TIMEOUT_MS,
    private val probeTimeoutMs: Long = PROBE_TIMEOUT_MS,
) {
    var state by mutableStateOf<AgentState>(AgentState.Idle)
        private set
    private var job: Job? = null
    private var decision: CompletableDeferred<Boolean>? = null
    /** Enter was sent and the command's end marker has not come back: it may still be running. */
    private var stepInFlight = false
    /** Characters were typed but Enter has not been sent: the line is only half a command. */
    private var lineDirty = false
    private var stepSeq = 0
    private var probeSeq = 0
    private val markerToken = System.nanoTime().toString(36)

    /**
     * The conversation, in order. Written only from the agent's own coroutine — [start]'s job
     * or a compaction it launched — so the backend can read it as an immutable [List] while
     * [next] is suspended; a copy-on-write list keeps a late mutation from corrupting a read.
     */
    private val entries = CopyOnWriteArrayList<AgentTurn>()

    /** The conversation as the UI sees it: entries, live status and the last reported usage. */
    private val chat = MutableStateFlow(
        AiChatState(emptyList(), AiChatStatus.Idle, null, null, null, null),
    )
    val chatState: StateFlow<AiChatState> = chat.asStateFlow()

    private var chatStatus = AiChatStatus.Idle
    private var lastUsage: AiUsage? = null
    private var lastContextUsed: Int? = null
    private var lastContextLimit: Int? = null
    private var replyModel: String? = null
    /** The command whose `run_command` call is being confirmed or executed; its result is owed. */
    private var pendingStep: AgentStep? = null
    /** Set when a compaction should run before the next request — by hand or at 95% of the limit. */
    @Volatile
    private var compactRequested = false
    /** The usage level the last compaction attempt saw; suppresses re-flagging without progress. */
    private var compactedAtTokens: Int? = null

    val active: Boolean get() = state is AgentState.Working || state is AgentState.Asking

    /**
     * Starts a task. [next] is asked for each turn with the conversation so far; [approval]
     * decides which commands wait for the person. The task becomes the newest
     * [AgentTurn.Human] entry — the conversation continues across tasks in the same session.
     */
    fun start(
        task: String,
        next: suspend (task: String, history: List<AgentTurn>) -> AgentReply,
        approval: AiApproval,
    ) {
        // A previous step's command may still be running on a real session; abort it before the
        // new task types, or the two would interleave on one line. ^C only goes out when the AI
        // actually has input outstanding — never at an idle prompt.
        val interruptFirst = stepInFlight || lineDirty
        job?.cancel()
        // The task counts as running from this call on, not from whenever the dispatcher
        // gets to the launched coroutine: a caller that checks [active] right after start
        // (the MCP chat tools do) would otherwise see the previous task's idle state and
        // take the new task for finished.
        state = AgentState.Working(task, null)
        chatStatus = AiChatStatus.Thinking
        publishChat()
        job = scope.launch {
            // The session watcher is this task's own child coroutine: it dies with the
            // job, so a finishing task can never cancel the watcher a newer start()
            // just launched — the shared watchJob field allowed exactly that. The job
            // is captured here, in this coroutine's context: read inside the watcher it
            // would be the watcher's own job instead.
            val self = coroutineContext.job
            val watcher = launch { watchSession(self) }
            try {
                // Bounded like every other write: a stalled channel must not park the
                // task before it even begins.
                if (interruptFirst) writeOrTimeout(byteArrayOf(0x03))
                run(task, next, approval)
            } finally {
                watcher.cancel()
            }
        }
    }

    private suspend fun run(
        task: String,
        next: suspend (task: String, history: List<AgentTurn>) -> AgentReply,
        approval: AiApproval,
    ) {
        // A call the last task left unanswered — stopped or ended mid-command — is recorded
        // as skipped now, so every tool call in the entries has its result before the next
        // request goes out.
        abandonPendingStep()
        // The working state goes out with the task entry: an observer that sees the new entry
        // while state and status still read idle would take the task for finished.
        // The session must prove it sits at a shell prompt before the AI's first command
        // goes out.
        state = AgentState.Working(task, null)
        chatStatus = AiChatStatus.Thinking
        entries += AgentTurn.Human(task)
        publishChat()
        when (probePrompt()) {
            PromptProbe.AtPrompt -> Unit
            PromptProbe.Busy -> {
                state = AgentState.NotAtPrompt
                chatStatus = AiChatStatus.Idle
                publishChat()
                return
            }
            PromptProbe.Gone -> {
                state = AgentState.Ended
                chatStatus = AiChatStatus.Idle
                publishChat()
                return
            }
        }
        while (true) {
            if (sessionEnded()) return
            if (compactRequested) {
                compactRequested = false
                state = AgentState.Working(task, null)
                compactEntries()
            }
            state = AgentState.Working(task, null)
            chatStatus = AiChatStatus.Thinking
            publishChat()
            // A backend bug must not leave the bar spinning forever; only cancellation escapes.
            val reply = try {
                next(task, entries)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("TerminalAgent", "ai backend request failed", e)
                AgentReply.Failed(AiFailure.Unexpected)
            }
            reply.meta.entries.forEach { entries += it }
            mergeMeta(reply.meta)
            publishChat()
            when (reply) {
                is AgentReply.Finished -> {
                    chatStatus = AiChatStatus.Idle
                    state = AgentState.Finished(reply.summary)
                    publishChat()
                    return
                }
                is AgentReply.Failed -> {
                    chatStatus = AiChatStatus.Idle
                    state = AgentState.Failed(reply.failure)
                    publishChat()
                    return
                }
                is AgentReply.Run -> {
                    val step = reply.step
                    if (sessionEnded()) return
                    pendingStep = step
                    if (approval.needsConfirmation(step.command)) {
                        // Publish decision before AwaitingConfirmation so an immediate answer() cannot be lost.
                        val answer = CompletableDeferred<Boolean>().also { decision = it }
                        state = AgentState.Asking(task, step)
                        chatStatus = AiChatStatus.AwaitingConfirmation
                        publishChat()
                        val run = answer.await()
                        decision = null
                        if (!run) {
                            entries += AgentTurn.Command(step, ran = false, output = emptyList())
                            pendingStep = null
                            publishChat()
                            continue
                        }
                    }
                    // The person may have taken a while to answer; the session can be gone by now.
                    if (sessionEnded()) return
                    state = AgentState.Working(task, step)
                    chatStatus = AiChatStatus.RunningCommand
                    publishChat()
                    val output = runStep(step)
                    if (output == null) {
                        // runStep only gives up when the session is gone; the watcher reports
                        // the same end, so the state lands either way. The owed tool result is
                        // recorded as skipped by the next task's abandonPendingStep.
                        chatStatus = AiChatStatus.Idle
                        state = AgentState.Ended
                        publishChat()
                        return
                    }
                    entries += AgentTurn.Command(step, ran = true, output = output)
                    pendingStep = null
                    publishChat()
                }
            }
        }
    }

    /**
     * Folds a reply's token accounting into the chat state and flags auto-compaction once the
     * reported use reaches 95% of the known limit. [AgentReplyMeta] fields are null when the
     * reply carried nothing new, so the last known values carry over — including across the
     * fast-path replies that answer a pending tool call without a new request.
     */
    private fun mergeMeta(meta: AgentReplyMeta) {
        meta.usage?.let { lastUsage = it }
        meta.contextUsedTokens?.let { lastContextUsed = it }
        meta.contextLimitTokens?.let { lastContextLimit = it }
        meta.model?.let { replyModel = it }
        val used = lastContextUsed
        val limit = lastContextLimit
        if (used != null && limit != null && limit > 0 &&
            used * COMPACT_AT_DENOMINATOR >= limit * COMPACT_AT_NUMERATOR && used != compactedAtTokens
        ) {
            compactRequested = true
        }
    }

    /**
     * Compresses the conversation: [chatOps] summarizes the entries before the newest safe
     * boundary and a [AgentTurn.Compacted] marker is inserted there, so later requests send
     * "system prompt + summary + the entries after the mark". A failed summary lands as an
     * inline [AgentTurn.Failed] entry instead — the conversation itself is untouched.
     */
    private suspend fun compactEntries() {
        val ops = chatOps
        val split = if (ops != null) compactionSplit(entries) else null
        if (ops == null || split == null) {
            chatStatus = AiChatStatus.Idle
            publishChat()
            return
        }
        chatStatus = AiChatStatus.Compacting
        publishChat()
        when (val summary = ops.summarize(entries.subList(0, split))) {
            is AiSummary.Done -> entries.add(split, AgentTurn.Compacted(summary.text))
            is AiSummary.Failed -> entries += AgentTurn.Failed(summary.failure)
        }
        compactedAtTokens = lastContextUsed
        chatStatus = AiChatStatus.Idle
        publishChat()
    }

    /**
     * Where the conversation may be cut for compaction: before a [AgentTurn.Human] or
     * [AgentTurn.Ai] entry — never inside a reply's command group, whose tool calls and
     * results must stay together — leaving at least [MIN_LIVE_ENTRIES] entries live and at
     * least [MIN_PREFIX_ENTRIES] to summarize. The newest such boundary wins, so compaction
     * always covers as much of the past as the recency window allows.
     */
    private fun compactionSplit(entries: List<AgentTurn>): Int? {
        val lastCompacted = entries.indexOfLast { it is AgentTurn.Compacted }
        var best = -1
        entries.forEachIndexed { index, entry ->
            if (index <= lastCompacted || entries.size - index < MIN_LIVE_ENTRIES) return@forEachIndexed
            if (entry is AgentTurn.Human || entry is AgentTurn.Ai) best = index
        }
        return best.takeIf { it >= MIN_PREFIX_ENTRIES }
    }

    /**
     * Asks the assistant to compress the conversation. While a task runs the request is
     * honored before the next model request; while idle a standalone pass summarizes the
     * entries as they are. Without a compaction backend it does nothing.
     */
    /**
     * Whether [requestCompaction] would compress anything now: there is a backend for it and
     * the conversation is long enough past its last mark to leave the recency window live.
     * The interface offers compaction only while this holds.
     */
    val canCompact: Boolean get() = chatOps != null && compactionSplit(entries) != null

    fun requestCompaction() {
        if (chatOps == null) return
        if (active) {
            compactRequested = true
        } else {
            job?.cancel()
            job = scope.launch {
                // A task may have started while this was queued; its own loop honors the flag.
                if (!active) compactEntries()
            }
        }
    }

    /**
     * Switches the conversation's model from the next request on — per session, the settings
     * default is untouched. The newest [AgentTurn.ModelSwitched] entry is what the backend
     * reads; choosing the current model again records nothing.
     */
    fun switchModel(model: String) {
        if (model.isBlank() || entries.lastModelSwitch() == model) return
        entries += AgentTurn.ModelSwitched(model)
        publishChat()
    }

    /** Records the command a stopped or ended task owed a result for as skipped by the person. */
    private fun abandonPendingStep() {
        val step = pendingStep ?: return
        pendingStep = null
        entries += AgentTurn.Command(step, ran = false, output = emptyList())
        publishChat()
    }

    private fun publishChat() {
        chat.value = AiChatState(
            entries = entries.toList(),
            status = chatStatus,
            usage = lastUsage,
            contextUsedTokens = lastContextUsed,
            contextLimitTokens = lastContextLimit,
            model = entries.lastModelSwitch() ?: replyModel,
        )
    }

    /**
     * Types and enters one command and reads its output back off the screen; null when the
     * session ended while the command ran, which [run] reports as [AgentState.Ended].
     */
    private suspend fun runStep(step: AgentStep): List<String>? {
        // The command's end marker rides its own input line: `;`-appending broke on a
        // trailing comment, operator or quote, while a second line lets the shell run
        // the marker after whatever the command did — `$?` still reads its status.
        val marker = newEndMarker()
        lineDirty = true
        if (!typeForAi(step.command)) return null
        val before = screenText()
        if (!writeOrTimeout("\r".toByteArray(StandardCharsets.UTF_8))) return null
        stepInFlight = true
        // lineDirty stays set through the marker line: a cancel mid-typing leaves a
        // partial `echo …` on the shell's input line for the next start() to ^C away.
        if (!typeForAi("echo ${marker}\$?")) return null
        if (!writeOrTimeout("\r".toByteArray(StandardCharsets.UTF_8))) return null
        lineDirty = false
        // If the wait is cancelled the marker may never arrive, so the flag stays set: the
        // command can still be running and the next start() must interrupt it first.
        return awaitStepOutput(before, step.command, marker).also { stepInFlight = false }
    }

    /**
     * Waits for the command's end marker — the `echo <marker>$?` sent as its own input
     * line after the command's Enter — so the next step only goes out once the shell is
     * back at a prompt. A marker that never
     * comes (a password prompt, a syntax error, `exec`) is interrupted with ^C after
     * [stepTimeoutMs], and the partial output still reaches the AI. Null means the session
     * ended while waiting.
     */
    private suspend fun awaitStepOutput(before: String, command: String, marker: String): List<String>? {
        val done = endMarkerPattern(marker)
        val deadline = System.nanoTime() + stepTimeoutMs * NANOS_PER_MS
        while (true) {
            if (!sessionAlive()) return null
            val text = screenText()
            if (done.containsMatchIn(text)) {
                return agentStepOutputLines(before, text, command, marker)
            }
            if (System.nanoTime() >= deadline) {
                // A channel that cannot take the interrupt is as good as gone; bound the write
                // so a stalled transport cannot freeze the task here forever.
                writeOrTimeout(byteArrayOf(0x03))
                delay(INTERRUPT_SETTLE_MS)
                val after = screenText()
                return agentStepOutputLines(before, after, command, marker) + TIMED_OUT_OUTPUT
            }
            delay(pollDelayMs)
        }
    }

    /**
     * Types `echo <marker>$?` and waits for the shell's answer before the task's first step.
     * The `$?` keeps the typed line itself from ever matching — only a shell that ran the
     * command prints marker+digit — so vim, python or a password prompt swallowing the line
     * simply never answers. The probe is the only input a refused start sends: no ^C, which
     * would land on the program the person is running. The probe never becomes a turn, so it
     * stays out of the AI's conversation and the entries.
     */
    private suspend fun probePrompt(): PromptProbe {
        if (!sessionAlive()) return PromptProbe.Gone
        val marker = newProbeMarker()
        lineDirty = true
        if (!typeForAi("echo $marker\$?")) return PromptProbe.Gone
        if (!writeOrTimeout("\r".toByteArray(StandardCharsets.UTF_8))) return PromptProbe.Gone
        lineDirty = false
        stepInFlight = true
        val answered = awaitProbeMarker(marker)
        stepInFlight = false
        return when {
            answered -> PromptProbe.AtPrompt
            sessionAlive() -> PromptProbe.Busy
            else -> PromptProbe.Gone
        }
    }

    /**
     * Polls for the probe's marker the way [awaitStepOutput] polls for a step's, but bounded
     * by [probeTimeoutMs] and without the interrupt: no marker in time means a program owns
     * the foreground, and ^C would hit it. False also covers the session dying mid-wait; the
     * caller tells the two apart through [sessionAlive].
     */
    private suspend fun awaitProbeMarker(marker: String): Boolean {
        val done = endMarkerPattern(marker)
        val deadline = System.nanoTime() + probeTimeoutMs * NANOS_PER_MS
        while (true) {
            if (!sessionAlive()) return false
            if (done.containsMatchIn(screenText())) return true
            if (System.nanoTime() >= deadline) return false
            delay(pollDelayMs)
        }
    }

    /** Unique per probe like an end marker, under its own prefix and counter. */
    private fun newProbeMarker(): String = "__ZT_AI_PROBE_${++probeSeq}_${markerToken}_"

    /** Unique per step, so a marker still in the scrollback can never pass for this step's. */
    private fun newEndMarker(): String = "__ZT_AI_END_${++stepSeq}_${markerToken}_"

    /** The marker as printed — followed by the exit status digits, unlike the typed `$?`. */
    private fun endMarkerPattern(marker: String): Regex =
        Regex("(" + Regex.escape(marker) + ")(\\d+)")

    /** The AI types a command the way a person would, so its work is visible on the line. */
    private suspend fun typeForAi(command: String): Boolean {
        var i = 0
        while (i < command.length) {
            val cp = command.codePointAt(i)
            if (!writeOrTimeout(String(Character.toChars(cp)).toByteArray(StandardCharsets.UTF_8))) return false
            delay(typingDelayMs)
            i += Character.charCount(cp)
        }
        return true
    }

    /**
     * A transport write that does not finish in [WRITE_TIMEOUT_MS] means the session cannot
     * take input — a stalled channel behind a still-open connection, for instance — so the
     * caller treats it like an ended session instead of waiting on it forever.
     */
    private suspend fun writeOrTimeout(bytes: ByteArray): Boolean =
        withTimeoutOrNull(WRITE_TIMEOUT_MS) { transport.write(bytes) } != null

    /**
     * ^C cancels whatever is on the line, as it would for a person or a stuck AI — but only when
     * the AI actually has input outstanding. At an idle prompt it would only draw a stray ^C.
     */
    private fun interruptLine() {
        if (!stepInFlight && !lineDirty) return
        scope.launch { writeOrTimeout(byteArrayOf(0x03)) }
    }

    /**
     * The session can die between suspension points — while the AI service answers or the
     * person decides — so a watcher polls it and ends the task the moment it is gone.
     * [owner] is the task's own job: once it is cancelled this watcher stops mattering, and
     * [endSession] ignores it if [job] has already moved on to a newer task.
     */
    private suspend fun watchSession(owner: Job) {
        while (true) {
            delay(watchDelayMs)
            if (!sessionAlive() && active && owner.isActive) {
                endSession(owner)
                return
            }
        }
    }

    /** Marks the task as ended by the session and reports whether it can run no more commands. */
    private fun sessionEnded(): Boolean {
        if (sessionAlive()) return false
        state = AgentState.Ended
        settleChat()
        return true
    }

    /** Nothing is in flight once a task ends, however it ended: the chat bar shows plain entries. */
    private fun settleChat() {
        chatStatus = AiChatStatus.Idle
        publishChat()
    }

    /** The person's answer to [AgentState.Asking]: run the command, or skip it and let the AI go on. */
    fun answer(run: Boolean) {
        decision?.complete(run)
    }

    /** A lost or replaced session ends the task without sending any more input. */
    fun endSession() = endSession(job)

    /**
     * Ends the task [owner] belongs to. A task's own watcher passes its job so that a
     * superseded job's watcher cannot end the newer task that replaced it; external
     * callers pass the live job itself.
     */
    private fun endSession(owner: Job?) {
        if (owner != null && job !== owner) return
        val interrupted = active
        job?.cancel()
        decision = null
        stepInFlight = false
        lineDirty = false
        if (interrupted) {
            state = AgentState.Ended
            settleChat()
        }
    }

    /** Stops only while the AI is operating; a finished or idle agent keeps its state. */
    fun stop() {
        if (!active) return
        job?.cancel()
        decision = null
        interruptLine()
        stepInFlight = false
        lineDirty = false
        state = AgentState.Stopped
        settleChat()
    }

    /** Switching the assistant off ends the task without a "stopped" mark; the line returns to the person. */
    fun stopQuietly() {
        if (!active) return
        job?.cancel()
        decision = null
        interruptLine()
        stepInFlight = false
        lineDirty = false
        state = AgentState.Idle
        settleChat()
    }

    /** Closes the finished or stopped bar. */
    fun dismiss() {
        state = AgentState.Idle
        settleChat()
    }

    /** What the startup probe found on the session. */
    private enum class PromptProbe { AtPrompt, Busy, Gone }

    private companion object {
        const val TAG = "TerminalAgent"
        const val AI_TYPING_MS = 18L
        const val OUTPUT_POLL_MS = 250L
        const val SESSION_WATCH_MS = 400L
        /** One command gets this long to print its end marker before the AI interrupts it. */
        const val STEP_TIMEOUT_MS = 300_000L
        /** The startup probe's wait for the shell's marker; a program holding the foreground never answers. */
        const val PROBE_TIMEOUT_MS = 3_000L
        /** How long to wait for the shell to show ^C and a fresh prompt after interrupting. */
        const val INTERRUPT_SETTLE_MS = 400L
        /** One write into the session; a channel this quiet is dead for interactive purposes. */
        const val WRITE_TIMEOUT_MS = 10_000L
        const val NANOS_PER_MS = 1_000_000L
        /** Auto-compaction fires once reported use reaches this share of the model's limit. */
        const val COMPACT_AT_NUMERATOR = 19
        const val COMPACT_AT_DENOMINATOR = 20
        /** Entries kept live after a compaction boundary; the rest become the summary. */
        const val MIN_LIVE_ENTRIES = 6
        /** Fewer summarized entries than this is not worth a request. */
        const val MIN_PREFIX_ENTRIES = 2
        /** Appended to a step's output when its command was interrupted for never finishing. */
        const val TIMED_OUT_OUTPUT = "[interrupted: the command did not finish in time]"
    }
}

/**
 * The lines a just-entered command added to the screen, for the next request: everything after
 * the line the command echoed on. When that line cannot be found — a cleared screen, the
 * alternate screen — the lines the text gained stand in, and a command that changed nothing
 * reports no output. With [endMarker], the marker line becomes the step's exit status and a
 * wrapped piece of the typed `echo <marker>$?` line drops out — including its first row,
 * which still carries "echo " plus a marker prefix. Capped so one step cannot flood the request.
 */
internal fun agentStepOutputLines(
    before: String,
    after: String,
    command: String,
    endMarker: String? = null,
): List<String> {
    val lines = after.lines()
    // The echoed command line anchors the cut: the last non-blank line before Enter must end the
    // command, so its tail identifies it even when the echo was still arriving at the snapshot.
    val tail = command.takeLast(ECHO_TAIL_CHARS)
    val anchor = before.lines().lastOrNull { it.isNotBlank() && (tail.isEmpty() || it.contains(tail)) }
    val echo = when {
        anchor != null -> lines.indexOfLast { it == anchor }
        tail.length >= MIN_SEARCH_CHARS -> lines.indexOfLast { it.contains(tail) }
        else -> -1
    }
    var output = when {
        echo >= 0 -> lines.drop(echo + 1)
        after == before -> emptyList()
        else -> {
            val gained = lines.size - before.lines().size
            if (gained > 0) lines.takeLast(gained) else lines.takeLast(FALLBACK_TAIL_LINES)
        }
    }
    if (endMarker != null) {
        val done = Regex("(" + Regex.escape(endMarker) + ")(\\d+)")
        output = output.mapNotNull { line ->
            val piece = line.trim()
            // The marker echo's wrapped first row reads "<prompt>echo <marker prefix>":
            // whatever follows the last "echo " and begins the marker is the typed line,
            // not the command's output.
            val echoTail = piece.substringAfterLast("echo ", "")
            when {
                done.containsMatchIn(line) -> done.replace(line) { "[exit code: ${it.groupValues[2]}]" }
                line.contains(endMarker) -> null
                // A wrapped row of the typed `echo <marker>$?` can hold a piece of the marker
                // or end in the literal `$?`; it belongs to the command line, not its output.
                piece.length >= MIN_MARKER_PIECE && endMarker.contains(piece) -> null
                echoTail.length >= MIN_ECHO_FRAGMENT && endMarker.startsWith(echoTail) -> null
                TYPED_MARKER_TAIL.matches(piece) -> null
                else -> line
            }
        }
    }
    return output.takeLast(MAX_STEP_OUTPUT_LINES)
}

private const val MAX_STEP_OUTPUT_LINES = 120
private const val FALLBACK_TAIL_LINES = 40
private const val ECHO_TAIL_CHARS = 24
/** Shorter tails match too many unrelated lines to search for safely. */
private const val MIN_SEARCH_CHARS = 12
/** Shorter pieces could be ordinary output that happens to sit inside the marker. */
private const val MIN_MARKER_PIECE = 6
/** Shorter "echo "-tails could be ordinary output; "__ZT" already cannot. */
private const val MIN_ECHO_FRAGMENT = 4
/** The typed suffix's tail: word characters closed by a literal `$?`. */
private val TYPED_MARKER_TAIL = Regex("[A-Za-z0-9_]*\\$\\?$")
