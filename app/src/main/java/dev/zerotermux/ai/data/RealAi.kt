package dev.zerotermux.ai.data

import dev.zerotermux.R
import dev.zerotermux.ai.AgentContext
import dev.zerotermux.ai.AgentReply
import dev.zerotermux.ai.AgentText
import dev.zerotermux.ai.AgentTurn
import dev.zerotermux.ai.AiCheck
import dev.zerotermux.ai.AiConnection
import dev.zerotermux.ai.AiFailure
import dev.zerotermux.ai.AiFormat
import dev.zerotermux.ai.AiSettings
import dev.zerotermux.environment.PackageManager
import dev.zerotermux.ai.isValidAiAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow

/**
 * The real assistant: it sends the configured connection's requests for the connection test, the
 * model list, and each step of a terminal task. Requests leave the device only through here, only
 * while the assistant is enabled with a saved connection, and only carry what the task sheet's
 * "includes" line promises: the task, the environment details the person allowed, and each step's
 * command and output — never the screen itself.
 */
internal class RealAi(
    private val keys: AiKeyStore,
    private val settings: StateFlow<AiSettings>,
) {
    /**
     * Times a real model-list request, the cheapest call both APIs offer. [apiKey] overrides the
     * stored key so the settings form can test a key that is not saved yet.
     */
    suspend fun check(connection: AiConnection, apiKey: String? = null): AiCheck {
        val key = apiKey?.takeIf { it.isNotBlank() } ?: keys.apiKey()
            ?: return AiCheck.Failed(AiFailure.NoKey)
        if (!isValidAiAddress(connection.address)) return AiCheck.Failed(AiFailure.Unreachable)
        val start = System.nanoTime()
        val response = try {
            AiHttp.call(
                AiApi.modelsCall(connection.format, connection.address, key),
                CHECK_TIMEOUT_MS,
                CHECK_TIMEOUT_MS,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: AiHttpException) {
            return AiCheck.Failed(e.failure)
        } catch (e: Exception) {
            return AiCheck.Failed(AiFailure.Unexpected)
        }
        AiApi.failureFor(connection.format, response)?.let { return AiCheck.Failed(it) }
        return try {
            // A 200 that is not a model list is a captive portal or the wrong address, not a pass.
            AiApi.modelIds(connection.format, response.body)
            AiCheck.Reachable(((System.nanoTime() - start) / 1_000_000).toInt())
        } catch (e: AiHttpException) {
            AiCheck.Failed(e.failure)
        }
    }

    /** The ids the service lists for this key; empty when the request fails for any reason. */
    suspend fun models(format: AiFormat, address: String, apiKey: String? = null): List<String> {
        val key = apiKey?.takeIf { it.isNotBlank() } ?: keys.apiKey() ?: return emptyList()
        if (!isValidAiAddress(address)) return emptyList()
        val response = try {
            AiHttp.call(AiApi.modelsCall(format, address, key), MODEL_TIMEOUT_MS, MODEL_TIMEOUT_MS)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return emptyList()
        }
        if (AiApi.failureFor(format, response) != null) return emptyList()
        return try {
            AiApi.modelIds(format, response.body)
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * One step of the agent loop, with the same inputs the mock gets plus the live settings: the
     * connection and "environment details" are read now, so a change mid-task applies to the next
     * request instead of the one the task started with.
     */
    suspend fun next(task: String, history: List<AgentTurn>, context: AgentContext): AgentReply {
        val current = settings.value
        val connection = current.connection ?: return AgentReply.Failed(AiFailure.NoConnection)
        // A connection saved before the address rules tightened still gets checked here.
        if (!isValidAiAddress(connection.address)) return AgentReply.Failed(AiFailure.Unreachable)
        if (history.size >= MAX_STEPS) {
            return AgentReply.Finished(
                AgentText.Res(R.string.ai_done_step_limit, listOf(MAX_STEPS.toString())),
            )
        }
        val apiKey = keys.apiKey() ?: return AgentReply.Failed(AiFailure.NoKey)
        val call = AiApi.chatCall(
            connection.format,
            connection,
            apiKey,
            system = SYSTEM_PROMPT,
            user = userMessage(task, history, current.sendContext, context),
        )
        val response = try {
            AiHttp.call(call, CHAT_CONNECT_TIMEOUT_MS, CHAT_READ_TIMEOUT_MS)
        } catch (e: CancellationException) {
            throw e
        } catch (e: AiHttpException) {
            return AgentReply.Failed(e.failure)
        } catch (e: Exception) {
            return AgentReply.Failed(AiFailure.Unexpected)
        }
        return try {
            AiApi.agentReply(AiApi.chatText(connection.format, response))
        } catch (e: AiHttpException) {
            AgentReply.Failed(e.failure)
        }
    }

    // region request assembly -------------------------------------------------

    /**
     * The user message: the task, the environment block (only while "environment details" is on),
     * then every step so far. Purposes are left out — they are for the person; the command and
     * its output are what the next decision needs.
     */
    private fun userMessage(
        task: String,
        history: List<AgentTurn>,
        sendContext: Boolean,
        context: AgentContext,
    ): String = buildString {
        append("Task: ").append(task.take(MAX_TASK_CHARS)).append('\n')
        if (sendContext) {
            append("\nEnvironment:\n")
            val packageManager = PackageManager.of(context.distribution)
            if (context.system == null && context.directory == null && packageManager == null) {
                append("- (unknown)\n")
            } else {
                context.system?.let { append("- system: ").append(it).append('\n') }
                packageManager?.let { append("- package manager: ").append(it.tool).append('\n') }
                context.directory?.let { append("- directory: ").append(it).append('\n') }
            }
        }
        append("\nSteps so far:\n")
        if (history.isEmpty()) {
            append("none\n")
        } else {
            val outputs = history.map { truncateOutput(it.output) }
            val shown = outputsWithinBudget(outputs)
            history.forEachIndexed { index, turn ->
                append(index + 1).append(". command: `").append(turn.step.command).append("`\n")
                if (!turn.ran) {
                    append("   skipped by the user\n")
                } else {
                    val lines = if (shown[index]) outputs[index] else listOf(OMITTED_OUTPUT)
                    append("   output:\n")
                    if (lines.isEmpty()) append("   (no output)\n")
                    else lines.forEach { append("   ").append(it).append('\n') }
                }
            }
        }
        append("\nReply with the next step as one JSON object.\n")
    }

    /**
     * Truncation rules, kept deliberately simple and documented for design.md: each step's output
     * keeps at most the last [MAX_OUTPUT_LINES] lines and [MAX_OUTPUT_CHARS] characters (long lines
     * are tail-cut at [MAX_LINE_CHARS] first), oldest content drops first; across all steps the
     * newest outputs may use at most [MAX_TOTAL_OUTPUT_CHARS] characters before older ones are
     * replaced by a marker. The model sees the tail of long output, which is where results and
     * errors are.
     */
    private fun truncateOutput(output: List<String>): List<String> {
        val lineCut = output.any { it.length > MAX_LINE_CHARS }
        val capped = output.map { tailChars(it, MAX_LINE_CHARS) }
        val tail = capped.takeLast(MAX_OUTPUT_LINES)
        var lines = tail
        var chars = lines.sumOf { it.length + 1 }
        while (lines.size > 1 && chars > MAX_OUTPUT_CHARS) {
            chars -= lines.first().length + 1
            lines = lines.drop(1)
        }
        val cut = lineCut || capped.size > MAX_OUTPUT_LINES || lines.size < tail.size
        return (if (cut) listOf(TRUNCATED_OUTPUT) else emptyList()) + lines
    }

    /** The newest-first budget: outputs fit while the running total stays under the cap. */
    private fun outputsWithinBudget(outputs: List<List<String>>): BooleanArray {
        val shown = BooleanArray(outputs.size)
        var budget = MAX_TOTAL_OUTPUT_CHARS
        for (i in outputs.indices.reversed()) {
            val cost = outputs[i].sumOf { it.length + 1 }
            if (cost > budget) break
            budget -= cost
            shown[i] = true
        }
        return shown
    }

    /** The last [max] characters of [text], never splitting a surrogate pair. */
    private fun tailChars(text: String, max: Int): String {
        if (text.length <= max) return text
        var start = text.length - max
        if (Character.isHighSurrogate(text[start])) start++
        return text.substring(start)
    }

    // endregion

    private companion object {
        const val MAX_STEPS = 25
        const val MAX_TASK_CHARS = 2000
        const val MAX_OUTPUT_LINES = 60
        const val MAX_OUTPUT_CHARS = 4000
        const val MAX_TOTAL_OUTPUT_CHARS = 48000
        const val MAX_LINE_CHARS = 500
        const val CHAT_CONNECT_TIMEOUT_MS = 15_000
        const val CHAT_READ_TIMEOUT_MS = 120_000
        const val CHECK_TIMEOUT_MS = 15_000
        const val MODEL_TIMEOUT_MS = 30_000
        const val TRUNCATED_OUTPUT = "[output truncated]"
        const val OMITTED_OUTPUT = "[earlier output omitted]"
    }
}

/*
 * Why this prompt: the model sees only this text and the user message built above, so every rule
 * the loop relies on has to live here. The reply must be a single JSON object because the parser
 * is strict; one command per reply keeps each step individually confirmable and its output
 * attributable; "purpose" and "summary" are shown to the person, so they are required to be short
 * and in the task's language; interactive or secret-reading commands are banned up front because
 * the on-device approval gate only sees the finished command text.
 */
private const val SYSTEM_PROMPT = """
You operate a Linux terminal on the user's Android device. Each reply you send is read as one JSON object: either the next single command to run, or a report that the task is done. After each command runs, its output comes back to you and you decide the next step.

Reply with exactly one JSON object and nothing else — no markdown, no code fences, no commentary:
{"action":"command","command":"<one shell command>","purpose":"<one short line saying what the command does>"}
{"action":"done","summary":"<one sentence saying what happened>"}

Rules:
- Look before you change: prefer read-only commands such as ls, cat, df, free and package queries until you know what the task needs.
- One command per reply, and it must not wait for input: no editors, pagers or programs that stay running, and nothing that asks for a password — if a step needs the user's password, answer "done" and say so.
- The "purpose" and "summary" are shown to the user: write them plainly, in the same language as the task.
- Command output may be cut off; when you need more, run a narrower command such as head, tail or grep instead of repeating the same one.
- If the person skipped a step, do not just repeat it; work around it or say honestly in "summary" that the task is not done.
- The session may be the phone's own Linux environment or a remote SSH host; write ordinary POSIX shell commands.
- Never put passwords, keys or tokens into a command.
"""
