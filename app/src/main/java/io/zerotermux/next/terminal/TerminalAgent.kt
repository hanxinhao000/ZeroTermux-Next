package io.zerotermux.next.terminal

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.zerotermux.next.ai.AgentReply
import io.zerotermux.next.ai.AgentStep
import io.zerotermux.next.ai.AgentText
import io.zerotermux.next.ai.AgentTurn
import io.zerotermux.next.ai.AiApproval
import io.zerotermux.next.ai.AiFailure
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal sealed interface AgentState {
    data object Idle : AgentState
    /** Working out the next step ([step] null) or running [step]. */
    data class Working(val task: String, val step: AgentStep?) : AgentState
    data class Asking(val task: String, val step: AgentStep) : AgentState
    data class Finished(val summary: AgentText) : AgentState
    data class Failed(val failure: AiFailure) : AgentState
    data object Stopped : AgentState
}

/**
 * Lets the AI operate one terminal session: it asks the AI for the next step, waits for the
 * person's go-ahead when [AiApproval] requires it, types and enters the command on the session's
 * transport, and repeats until the AI reports the task done or the person stops it. While it
 * runs, the person's own input is paused; a real transport's program output simply arrives, and
 * the lines it added to the screen become the step's output for the next request.
 */
@Stable
internal class TerminalAgent(
    private val scope: CoroutineScope,
    private val transport: TerminalTransport,
    private val screenText: () -> String,
) {
    var state by mutableStateOf<AgentState>(AgentState.Idle)
        private set
    private var job: Job? = null
    private var decision: CompletableDeferred<Boolean>? = null
    private val scripted = transport as? ScriptedTransport

    val active: Boolean get() = state is AgentState.Working || state is AgentState.Asking

    /**
     * Starts a task. [next] is asked for each step with everything that happened so far and what
     * the screen shows now; [approval] decides which commands wait for the person.
     */
    fun start(
        task: String,
        next: suspend (task: String, history: List<AgentTurn>, screen: String) -> AgentReply,
        approval: AiApproval,
    ) {
        job?.cancel()
        interruptLine()
        job = scope.launch { run(task, next, approval) }
    }

    private suspend fun run(
        task: String,
        next: suspend (task: String, history: List<AgentTurn>, screen: String) -> AgentReply,
        approval: AiApproval,
    ) {
        val history = mutableListOf<AgentTurn>()
        while (true) {
            state = AgentState.Working(task, null)
            // A backend bug must not leave the bar spinning forever; only cancellation escapes.
            val reply = try {
                next(task, history, screenText())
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
                    state = AgentState.Working(task, step)
                    scripted?.markAiInput()
                    typeForAi(step.command)
                    // A real program's output is read back off the screen; a scripted one prints
                    // the step's canned lines itself, so its output is already known.
                    val before = if (scripted == null) screenText() else null
                    enterForAi(step)
                    val output = if (scripted != null) {
                        step.output
                    } else {
                        awaitStepOutput(before.orEmpty(), step.command)
                    }
                    history += AgentTurn(step, ran = true, output = output)
                }
            }
        }
    }

    /**
     * Waits until the screen text stops changing, then reads back what the command printed.
     * There is no exit status on a terminal, so "finished" means the screen went quiet; a command
     * that stays silent forever is declared done early, which the next steps simply work around.
     */
    private suspend fun awaitStepOutput(before: String, command: String): List<String> {
        var last = screenText()
        var stable = 0
        while (stable < QUIET_POLLS) {
            delay(OUTPUT_POLL_MS)
            val now = screenText()
            if (now == last) stable++ else {
                last = now
                stable = 0
            }
        }
        return agentStepOutputLines(before, last, command)
    }

    /** The AI types a command the way a person would, so its work is visible on the line. */
    private suspend fun typeForAi(command: String) {
        var i = 0
        while (i < command.length) {
            val cp = command.codePointAt(i)
            transport.write(String(Character.toChars(cp)).toByteArray(StandardCharsets.UTF_8))
            delay(AI_TYPING_MS)
            i += Character.charCount(cp)
        }
    }

    /** The AI presses Enter; a scripted transport then prints the step's canned output a line at a time. */
    private suspend fun enterForAi(step: AgentStep) {
        transport.write("\r".toByteArray(StandardCharsets.UTF_8))
        val scripted = scripted ?: return
        step.output.forEach {
            delay(AI_OUTPUT_LINE_MS)
            scripted.programOutput(it)
        }
    }

    /** ^C cancels whatever is on the line, as it would for a person or a stuck AI. */
    private fun interruptLine() {
        scope.launch { transport.write(byteArrayOf(0x03)) }
    }

    /** The person's answer to [AgentState.Asking]: run the command, or skip it and let the AI go on. */
    fun answer(run: Boolean) {
        decision?.complete(run)
    }

    /** Stops only while the AI is operating; a finished or idle agent keeps its state. */
    fun stop() {
        if (!active) return
        job?.cancel()
        decision = null
        interruptLine()
        state = AgentState.Stopped
    }

    /** Switching the assistant off ends the task without a "stopped" mark; the line returns to the person. */
    fun stopQuietly() {
        if (!active) return
        job?.cancel()
        decision = null
        interruptLine()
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
        /** Screen polls with no change in a row before the command counts as finished. */
        const val QUIET_POLLS = 6
    }
}

/**
 * The lines a just-entered command added to the screen, for the next request: everything after
 * the line the command echoed on. When that line cannot be found — a cleared screen, the
 * alternate screen — the lines the text gained stand in, and a command that changed nothing
 * reports no output. Capped so one step cannot flood the request.
 */
internal fun agentStepOutputLines(before: String, after: String, command: String): List<String> {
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
    val output = when {
        echo >= 0 -> lines.drop(echo + 1)
        after == before -> emptyList()
        else -> {
            val gained = lines.size - before.lines().size
            if (gained > 0) lines.takeLast(gained) else lines.takeLast(FALLBACK_TAIL_LINES)
        }
    }
    return output.takeLast(MAX_STEP_OUTPUT_LINES)
}

private const val MAX_STEP_OUTPUT_LINES = 120
private const val FALLBACK_TAIL_LINES = 40
private const val ECHO_TAIL_CHARS = 24
/** Shorter tails match too many unrelated lines to search for safely. */
private const val MIN_SEARCH_CHARS = 12
