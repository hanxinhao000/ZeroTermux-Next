package dev.zerotermux.terminal

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.zerotermux.ai.AgentReply
import dev.zerotermux.ai.AgentStep
import dev.zerotermux.ai.AgentText
import dev.zerotermux.ai.AgentTurn
import dev.zerotermux.ai.AiApproval
import dev.zerotermux.ai.AiFailure
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
}

/**
 * Lets the AI operate one terminal session: it asks the AI for the next step, waits for the
 * person's go-ahead when [AiApproval] requires it, types and enters the command on the session's
 * transport, and repeats until the AI reports the task done or the person stops it. On a real
 * session a step only counts as done once the command's own end marker comes back on screen —
 * there is no exit status on a terminal — and a session that ends or drops its link stops the
 * task at once instead of typing into the void. While it runs, the person's own input is paused;
 * a real transport's program output simply arrives, and the lines it added to the screen become
 * the step's output for the next request.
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
    private val typingDelayMs: Long = AI_TYPING_MS,
    private val pollDelayMs: Long = OUTPUT_POLL_MS,
    private val watchDelayMs: Long = SESSION_WATCH_MS,
    private val stepTimeoutMs: Long = STEP_TIMEOUT_MS,
) {
    var state by mutableStateOf<AgentState>(AgentState.Idle)
        private set
    private var job: Job? = null
    private var watchJob: Job? = null
    private var decision: CompletableDeferred<Boolean>? = null
    private val scripted = transport as? ScriptedTransport
    /** Enter was sent and the command's end marker has not come back: it may still be running. */
    private var stepInFlight = false
    /** Characters were typed but Enter has not been sent: the line is only half a command. */
    private var lineDirty = false
    private var stepSeq = 0
    private val markerToken = System.nanoTime().toString(36)

    val active: Boolean get() = state is AgentState.Working || state is AgentState.Asking

    /**
     * Starts a task. [next] is asked for each step with everything that happened so far;
     * [approval] decides which commands wait for the person.
     */
    fun start(
        task: String,
        next: suspend (task: String, history: List<AgentTurn>) -> AgentReply,
        approval: AiApproval,
    ) {
        // A previous step's command may still be running on a real session; abort it before the
        // new task types, or the two would interleave on one line. ^C only goes out when the AI
        // actually has input outstanding — never at an idle prompt.
        val interruptFirst = scripted != null || stepInFlight || lineDirty
        job?.cancel()
        watchJob?.cancel()
        job = scope.launch {
            if (interruptFirst) transport.write(byteArrayOf(0x03))
            run(task, next, approval)
        }
        watchJob = scope.launch { watchSession() }
    }

    private suspend fun run(
        task: String,
        next: suspend (task: String, history: List<AgentTurn>) -> AgentReply,
        approval: AiApproval,
    ) {
        val history = mutableListOf<AgentTurn>()
        try {
            while (true) {
                if (sessionEnded()) return
                state = AgentState.Working(task, null)
                // A backend bug must not leave the bar spinning forever; only cancellation escapes.
                val reply = try {
                    next(task, history)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AgentReply.Failed(AiFailure.Unexpected)
                }
                when (reply) {
                    is AgentReply.Finished -> {
                        state = AgentState.Finished(reply.summary)
                        return
                    }
                    is AgentReply.Failed -> {
                        state = AgentState.Failed(reply.failure)
                        return
                    }
                    is AgentReply.Run -> {
                        val step = reply.step
                        if (sessionEnded()) return
                        if (approval.needsConfirmation(step.command)) {
                            state = AgentState.Asking(task, step)
                            val answer = CompletableDeferred<Boolean>().also { decision = it }
                            val run = answer.await()
                            decision = null
                            if (!run) {
                                history += AgentTurn(step, ran = false, output = emptyList())
                                continue
                            }
                        }
                        // The person may have taken a while to answer; the session can be gone by now.
                        if (sessionEnded()) return
                        state = AgentState.Working(task, step)
                        val output = runStep(step)
                        if (output == null) {
                            // runStep only gives up when the session is gone; the watcher may
                            // already be cancelled by the finally below, so say it here.
                            state = AgentState.Ended
                            return
                        }
                        history += AgentTurn(step, ran = true, output = output)
                    }
                }
            }
        } finally {
            watchJob?.cancel()
        }
    }

    /**
     * Types and enters one step and reads its output back off the screen; null when the session
     * ended while the command ran, which [run] reports as [AgentState.Ended].
     */
    private suspend fun runStep(step: AgentStep): List<String>? {
        val scripted = scripted
        if (scripted != null) {
            scripted.markAiInput()
            typeForAi(step.command)
            enterForAi(step)
            return step.output
        }
        // The command carries its own end marker, so "finished" is the shell saying so rather
        // than the screen merely going quiet.
        val marker = newEndMarker()
        lineDirty = true
        if (!typeForAi(step.command + endMarkerSuffix(marker))) return null
        val before = screenText()
        if (!writeOrTimeout("\r".toByteArray(StandardCharsets.UTF_8))) return null
        lineDirty = false
        stepInFlight = true
        // If the wait is cancelled the marker may never arrive, so the flag stays set: the
        // command can still be running and the next start() must interrupt it first.
        return awaitStepOutput(before, step.command, marker).also { stepInFlight = false }
    }

    /**
     * Waits for the command's end marker — the `echo <marker>$?` appended to the typed line —
     * so the next step only goes out once the shell is back at a prompt. A marker that never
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

    /** Unique per step, so a marker still in the scrollback can never pass for this step's. */
    private fun newEndMarker(): String = "__ZT_AI_END_${++stepSeq}_${markerToken}_"

    /** Typed after the command: the shell prints the marker plus the command's exit status. */
    private fun endMarkerSuffix(marker: String): String = "; echo ${marker}\$?"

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

    /** A scripted transport prints the step's canned output a line at a time after Enter. */
    private suspend fun enterForAi(step: AgentStep) {
        transport.write("\r".toByteArray(StandardCharsets.UTF_8))
        val scripted = scripted ?: return
        step.output.forEach {
            delay(AI_OUTPUT_LINE_MS)
            scripted.programOutput(it)
        }
    }

    /**
     * ^C cancels whatever is on the line, as it would for a person or a stuck AI — but only when
     * the AI actually has input outstanding. At an idle prompt it would only draw a stray ^C.
     */
    private fun interruptLine() {
        if (scripted == null && !stepInFlight && !lineDirty) return
        scope.launch { writeOrTimeout(byteArrayOf(0x03)) }
    }

    /**
     * The session can die between suspension points — while the AI service answers or the
     * person decides — so a watcher polls it and ends the task the moment it is gone.
     */
    private suspend fun watchSession() {
        while (true) {
            delay(watchDelayMs)
            if (!sessionAlive() && active) {
                endSession()
                return
            }
        }
    }

    /** Marks the task as ended by the session and reports whether it can run no more commands. */
    private fun sessionEnded(): Boolean {
        if (sessionAlive()) return false
        state = AgentState.Ended
        return true
    }

    /** The person's answer to [AgentState.Asking]: run the command, or skip it and let the AI go on. */
    fun answer(run: Boolean) {
        decision?.complete(run)
    }

    /** A lost or replaced session ends the task without sending any more input. */
    fun endSession() {
        val interrupted = active
        job?.cancel()
        watchJob?.cancel()
        decision = null
        stepInFlight = false
        lineDirty = false
        if (interrupted) state = AgentState.Ended
    }

    /** Stops only while the AI is operating; a finished or idle agent keeps its state. */
    fun stop() {
        if (!active) return
        job?.cancel()
        watchJob?.cancel()
        decision = null
        interruptLine()
        stepInFlight = false
        lineDirty = false
        state = AgentState.Stopped
    }

    /** Switching the assistant off ends the task without a "stopped" mark; the line returns to the person. */
    fun stopQuietly() {
        if (!active) return
        job?.cancel()
        watchJob?.cancel()
        decision = null
        interruptLine()
        stepInFlight = false
        lineDirty = false
        state = AgentState.Idle
    }

    /** Closes the finished or stopped bar. */
    fun dismiss() {
        state = AgentState.Idle
    }

    private companion object {
        const val AI_TYPING_MS = 18L
        const val AI_OUTPUT_LINE_MS = 160L
        const val OUTPUT_POLL_MS = 250L
        const val SESSION_WATCH_MS = 400L
        /** One command gets this long to print its end marker before the AI interrupts it. */
        const val STEP_TIMEOUT_MS = 300_000L
        /** How long to wait for the shell to show ^C and a fresh prompt after interrupting. */
        const val INTERRUPT_SETTLE_MS = 400L
        /** One write into the session; a channel this quiet is dead for interactive purposes. */
        const val WRITE_TIMEOUT_MS = 10_000L
        const val NANOS_PER_MS = 1_000_000L
        /** Appended to a step's output when its command was interrupted for never finishing. */
        const val TIMED_OUT_OUTPUT = "[interrupted: the command did not finish in time]"
    }
}

/**
 * The lines a just-entered command added to the screen, for the next request: everything after
 * the line the command echoed on. When that line cannot be found — a cleared screen, the
 * alternate screen — the lines the text gained stand in, and a command that changed nothing
 * reports no output. With [endMarker], the marker line becomes the step's exit status and a
 * wrapped piece of the typed suffix drops out. Capped so one step cannot flood the request.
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
            when {
                done.containsMatchIn(line) -> done.replace(line) { "[exit code: ${it.groupValues[2]}]" }
                line.contains(endMarker) -> null
                // A wrapped row of the typed `echo <marker>$?` can hold a piece of the marker
                // or end in the literal `$?`; it belongs to the command line, not its output.
                piece.length >= MIN_MARKER_PIECE && endMarker.contains(piece) -> null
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
/** The typed suffix's tail: word characters closed by a literal `$?`. */
private val TYPED_MARKER_TAIL = Regex("[A-Za-z0-9_]*\\$\\?$")
