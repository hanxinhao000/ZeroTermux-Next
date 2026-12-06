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
) {
    /** The terminal offers the assistant only when it is on and has somewhere to send requests. */
    val ready: Boolean get() = enabled && connection != null
}

/** What the assistant answers in the terminal: a command to put on the command line, and what it does. */
internal data class AiSuggestion(val command: String?, val explanation: Int, val explanationArgs: List<String> = emptyList())

/** The package manager the suggested commands use, from the environment the terminal runs in. */
internal enum class PackageManager(val install: String, val upgrade: String) {
    Apt("sudo apt install", "sudo apt update && sudo apt upgrade"),
    Apk("apk add", "apk update && apk upgrade"),
    Pkg("pkg install", "pkg upgrade"),
}

/** The result of trying a connection before relying on it. */
internal sealed interface AiCheck {
    data class Reachable(val latencyMs: Int) : AiCheck
    data class Failed(val reason: Int) : AiCheck
}
