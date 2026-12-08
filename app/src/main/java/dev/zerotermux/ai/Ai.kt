package dev.zerotermux.ai

import androidx.annotation.StringRes
import dev.zerotermux.R
import java.net.URI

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

/**
 * Where the assistant sends requests. The key itself never lives here: it is sealed with the
 * Android Keystore by `ai/data/AiKeyStore`, and [apiKeySet] only records that one is stored.
 */
internal data class AiConnection(
    val format: AiFormat,
    val address: String,
    val model: String,
    val apiKeySet: Boolean,
)

/**
 * [sendContext]: requests carry the environment's distribution and current folder. The output of
 * the commands the AI runs is always sent, since the AI decides each next step from it.
 */
internal data class AiSettings(
    val enabled: Boolean,
    val connection: AiConnection?,
    val sendContext: Boolean = true,
    val approval: AiApproval = AiApproval.ReadOnly,
) {
    /** The terminal offers the assistant only when it is on and has a usable connection. */
    val ready: Boolean get() = enabled && connection?.apiKeySet == true
}

/** How much the AI may run in the terminal before it stops and asks. */
internal enum class AiApproval(val label: Int) {
    /** Commands that only read run at once; anything that changes the system waits for the person. */
    ReadOnly(R.string.ai_approval_read_only),
    Every(R.string.ai_approval_every),
    None(R.string.ai_approval_none),
    ;

    /** Read-only is judged on this device from the command itself, see [isReadOnlyCommand]. */
    fun needsConfirmation(command: String): Boolean = when (this) {
        ReadOnly -> !isReadOnlyCommand(command)
        Every -> true
        // "Run everything" still asks for the two things no mode should send blind: commands
        // with invisible characters and commands that read keys or the environment.
        None -> alwaysRequiresConfirmation(command)
    }
}

/**
 * Text the person sees: either a fixed string resource, or a sentence the model wrote for this
 * reply. The real backend cannot name resources, so its text arrives as [Literal]; the terminal
 * resolves [Res] through the string resources and shows [Literal] as sent.
 */
internal sealed interface AgentText {
    data class Res(@StringRes val id: Int, val args: List<String> = emptyList()) : AgentText
    data class Literal(val text: String) : AgentText
}

/** One command the AI runs, what it is for, and (until the runtime core runs it for real) its output. */
internal data class AgentStep(
    val command: String,
    val purpose: AgentText,
    val output: List<String> = emptyList(),
)

/** What happened to a step: run, with its output, or skipped by the person. The AI decides the next step from these. */
internal data class AgentTurn(val step: AgentStep, val ran: Boolean, val output: List<String>)

/**
 * What came back when the AI was asked for the next step: run another command, report that the
 * task is done, or say the request itself failed — each failure kind has its own wording on screen.
 */
internal sealed interface AgentReply {
    data class Run(val step: AgentStep) : AgentReply
    data class Finished(val summary: AgentText) : AgentReply
    data class Failed(val failure: AiFailure) : AgentReply
}

/** Where a task runs; sent only while "environment details" is on, and each part may be absent. */
internal data class AgentContext(val system: String?, val directory: String?)

/**
 * Why talking to the AI service failed. The UI maps each kind to its own wording, so no raw
 * exception text or provider error code ever reaches the person.
 */
internal enum class AiFailure(val label: Int) {
    /** No API key is stored for the saved connection. */
    NoKey(R.string.ai_check_no_key),
    /** The connection was removed while a task was still running. */
    NoConnection(R.string.ai_fail_no_connection),
    /** DNS, refused connection, TLS or cleartext policy kept the request from arriving. */
    Unreachable(R.string.ai_fail_unreachable),
    /** The service accepted the connection but did not answer in time. */
    Timeout(R.string.ai_fail_timeout),
    /** The service rejected the API key (401/403 or the provider's auth error). */
    Unauthorized(R.string.ai_fail_unauthorized),
    /** The service asked the client to slow down (429 or its rate-limit error). */
    RateLimited(R.string.ai_fail_rate_limited),
    /** The service refused the request itself: a bad request, a redirect, or the model declining. */
    Rejected(R.string.ai_fail_rejected),
    /** The service answered with a server-side error (5xx or its overloaded error). */
    Server(R.string.ai_fail_server),
    /** The answer could not be read: not JSON, missing fields, or not the agreed reply shape. */
    Malformed(R.string.ai_fail_malformed),
    /** Anything else that went wrong on this device. */
    Unexpected(R.string.ai_fail_unexpected),
    ;
}

/** The result of trying a connection before relying on it. */
internal sealed interface AiCheck {
    data class Reachable(val latencyMs: Int) : AiCheck
    data class Failed(val failure: AiFailure) : AiCheck
}

/** Loopback hosts may speak plain http: a local model server commonly listens there. */
private val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1", "::1")

/**
 * An https base address with a host; plain http stays allowed only for the device's own loopback
 * addresses, where a local model server commonly listens — anywhere else the API key and the
 * terminal output would cross the network in cleartext.
 */
internal fun isValidAiAddress(address: String): Boolean {
    val uri = runCatching { URI(address) }.getOrNull() ?: return false
    val host = uri.host?.lowercase()?.removePrefix("[")?.removeSuffix("]")?.removeSuffix(".")
    if (host.isNullOrEmpty()) return false
    return when (uri.scheme?.lowercase()) {
        "https" -> true
        "http" -> host in LOOPBACK_HOSTS
        else -> false
    }
}
