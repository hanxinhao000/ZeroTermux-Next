package io.zerotermux.next.ai

import io.zerotermux.next.R

/**
 * The two request formats nearly every AI service accepts: OpenAI's Chat Completions (also offered
 * by many other providers and local servers) and Anthropic's Messages API.
 */
internal enum class AiFormat(
    val label: Int,
    /** Which services speak this format, shown under the choice so people can pick without knowing the term. */
    val description: Int,
    val defaultAddress: String,
    val modelExample: String,
) {
    OpenAi(R.string.ai_format_openai, R.string.ai_format_openai_body, "https://api.openai.com/v1", "gpt-4o-mini"),
    Anthropic(R.string.ai_format_anthropic, R.string.ai_format_anthropic_body, "https://api.anthropic.com", "claude-sonnet-5-5"),
}

/** Where the assistant sends requests. The prototype records only that a key was entered, never the key. */
internal data class AiConnection(
    val format: AiFormat,
    val address: String,
    val model: String,
    val apiKeySet: Boolean,
)

/**
 * [sendContext]: requests carry the environment's distribution and current folder.
 * [sendOutput]: requests also carry the terminal's recent output, which may contain file names and other data.
 */
internal data class AiSettings(
    val enabled: Boolean,
    val connection: AiConnection?,
    val sendContext: Boolean = true,
    val sendOutput: Boolean = false,
    val approval: AiApproval = AiApproval.ReadOnly,
) {
    /** The terminal offers the assistant only when it is on and has somewhere to send requests. */
    val ready: Boolean get() = enabled && connection != null
}

/** How much the AI may run in the terminal before it stops and asks. */
internal enum class AiApproval(val label: Int) {
    /** Commands that only read run at once; anything that changes the system waits for the person. */
    ReadOnly(R.string.ai_approval_read_only),
    Every(R.string.ai_approval_every),
    None(R.string.ai_approval_none),
    ;

    fun needsConfirmation(step: AgentStep): Boolean = when (this) {
        ReadOnly -> !step.readOnly
        Every -> true
        None -> false
    }
}

/** One command the AI runs, what it is for, and (until the runtime core runs it for real) its output. */
internal data class AgentStep(
    val command: String,
    val readOnly: Boolean,
    val purpose: Int,
    val purposeArgs: List<String> = emptyList(),
    val output: List<String> = emptyList(),
)

/** The AI's answer when asked what to do next: run another command, or report that the task is done. */
internal sealed interface AgentReply {
    data class Run(val step: AgentStep) : AgentReply
    data class Finished(val summary: Int, val summaryArgs: List<String> = emptyList()) : AgentReply
}

/** The package manager the AI's commands use, from the environment the terminal runs in. */
internal enum class PackageManager(val refresh: String, val install: String, val upgrade: String) {
    Apt("sudo apt update", "sudo apt install -y", "sudo apt upgrade -y"),
    Apk("apk update", "apk add", "apk upgrade"),
    Pkg("pkg update", "pkg install -y", "pkg upgrade -y"),
}

/** The result of trying a connection before relying on it. */
internal sealed interface AiCheck {
    data class Reachable(val latencyMs: Int) : AiCheck
    data class Failed(val reason: Int) : AiCheck
}
