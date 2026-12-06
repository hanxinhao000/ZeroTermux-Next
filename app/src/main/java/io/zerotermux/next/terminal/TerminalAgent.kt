package io.zerotermux.next.terminal

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.zerotermux.next.ai.AgentReply
import io.zerotermux.next.ai.AgentStep
import io.zerotermux.next.ai.AgentTurn
import io.zerotermux.next.ai.AiApproval
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal sealed interface AgentState {
    data object Idle : AgentState
    /** Working out the next step ([step] null) or running [step]. */
    data class Working(val task: String, val step: AgentStep?) : AgentState
    data class Asking(val task: String, val step: AgentStep) : AgentState
    data class Finished(val summary: Int, val summaryArgs: List<String>) : AgentState
    data object Stopped : AgentState
}

/**
 * Lets the AI operate one terminal session: it asks the AI for the next step, waits for the
 * person's go-ahead when [AiApproval] requires it, types and enters the command, and repeats until
 * the AI reports the task done or the person stops it. While it runs, the person's own input is paused.
 */
@Stable
internal class TerminalAgent(
    private val scope: CoroutineScope,
    private val input: TerminalInput,
) {
    var state by mutableStateOf<AgentState>(AgentState.Idle)
        private set
    private var job: Job? = null
    private var decision: CompletableDeferred<Boolean>? = null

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
        job?.cancel()
        input.clearLine()
        job = scope.launch { run(task, next, approval) }
    }

    private suspend fun run(
        task: String,
        next: suspend (task: String, history: List<AgentTurn>) -> AgentReply,
        approval: AiApproval,
    ) {
        val history = mutableListOf<AgentTurn>()
        while (true) {
            state = AgentState.Working(task, null)
            when (val reply = next(task, history)) {
                is AgentReply.Finished -> {
                    state = AgentState.Finished(reply.summary, reply.summaryArgs)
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
                    input.typeForAi(step.command)
                    input.enterForAi(step.command, step.output)
                    history += AgentTurn(step, ran = true, output = step.output)
                }
            }
        }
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
        input.clearLine()
        state = AgentState.Stopped
    }

    /** Switching the assistant off ends the task without a "stopped" mark; the line returns to the person. */
    fun stopQuietly() {
        if (!active) return
        job?.cancel()
        decision = null
        input.clearLine()
        state = AgentState.Idle
    }

    /** Closes the finished or stopped bar. */
    fun dismiss() {
        state = AgentState.Idle
    }
}
