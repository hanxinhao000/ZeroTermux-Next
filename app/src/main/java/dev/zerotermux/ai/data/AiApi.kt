package dev.zerotermux.ai.data

import dev.zerotermux.ai.AgentReply
import dev.zerotermux.ai.AgentStep
import dev.zerotermux.ai.AgentText
import dev.zerotermux.ai.AiConnection
import dev.zerotermux.ai.AiFailure
import dev.zerotermux.ai.AiFormat
import dev.zerotermux.ai.containsForbiddenCommandChars
import org.json.JSONArray
import org.json.JSONObject

/**
 * The wire format of the two supported APIs, kept apart from transport ([AiHttp]) and the agent
 * loop ([RealAi]) so request assembly and reply parsing are testable without a server. Only
 * org.json is used; nothing here knows about Android.
 */
internal object AiApi {
    private const val ANTHROPIC_VERSION = "2023-06-01"
    private const val MODELS_PAGE_LIMIT = 100
    private const val MAX_REPLY_TOKENS = 2048

    // region requests ---------------------------------------------------------

    /** The chat-completion request for one step; [system] and [user] are the whole conversation. */
    fun chatCall(
        format: AiFormat,
        connection: AiConnection,
        apiKey: String,
        system: String,
        user: String,
    ): AiHttpCall {
        val base = connection.address.trim().trimEnd('/')
        return when (format) {
            AiFormat.OpenAi -> AiHttpCall(
                method = "POST",
                url = "$base/chat/completions",
                headers = listOf(
                    "Authorization" to "Bearer $apiKey",
                    "Content-Type" to "application/json",
                ),
                // Only model and messages are sent: temperature and token caps are optional in the
                // spec but rejected by reasoning models and some local servers, so they stay out.
                body = JSONObject()
                    .put("model", connection.model)
                    .put(
                        "messages",
                        JSONArray()
                            .put(JSONObject().put("role", "system").put("content", system))
                            .put(JSONObject().put("role", "user").put("content", user)),
                    )
                    .toString(),
            )
            AiFormat.Anthropic -> AiHttpCall(
                method = "POST",
                url = "${base.removeSuffix("/v1")}/v1/messages",
                headers = listOf(
                    "x-api-key" to apiKey,
                    "anthropic-version" to ANTHROPIC_VERSION,
                    "Content-Type" to "application/json",
                ),
                // max_tokens is required here; the reply is one small JSON object, so 2048 is ample.
                body = JSONObject()
                    .put("model", connection.model)
                    .put("max_tokens", MAX_REPLY_TOKENS)
                    .put("system", system)
                    .put(
                        "messages",
                        JSONArray().put(JSONObject().put("role", "user").put("content", user)),
                    )
                    .toString(),
            )
        }
    }

    /** The model-list request used by "choose from the provider's list" and by the connection test. */
    fun modelsCall(format: AiFormat, address: String, apiKey: String): AiHttpCall {
        val base = address.trim().trimEnd('/')
        return when (format) {
            AiFormat.OpenAi -> AiHttpCall(
                method = "GET",
                url = "$base/models",
                headers = listOf("Authorization" to "Bearer $apiKey"),
                body = null,
            )
            AiFormat.Anthropic -> AiHttpCall(
                method = "GET",
                url = "${base.removeSuffix("/v1")}/v1/models?limit=$MODELS_PAGE_LIMIT",
                headers = listOf("x-api-key" to apiKey, "anthropic-version" to ANTHROPIC_VERSION),
                body = null,
            )
        }
    }

    // endregion

    // region responses --------------------------------------------------------

    /**
     * Maps an HTTP response to a failure kind, or null on success. The provider's own error body
     * names the reason more precisely than the status does, so it is read first; the status is
     * the fallback for bodies that are not JSON.
     */
    fun failureFor(format: AiFormat, response: AiHttpResponse): AiFailure? {
        if (response.status in 200..299) return null
        val error = runCatching { JSONObject(response.body).optJSONObject("error") }.getOrNull()
        val kind = (error?.optString("type") ?: error?.optString("code").orEmpty()).lowercase()
        return when {
            kind.contains("auth") || kind.contains("permission") || kind.contains("key") -> AiFailure.Unauthorized
            kind.contains("rate") || kind.contains("quota") || kind.contains("limit") -> AiFailure.RateLimited
            kind.contains("overload") -> AiFailure.Server
            response.status == 401 || response.status == 403 -> AiFailure.Unauthorized
            response.status == 429 -> AiFailure.RateLimited
            response.status in 500..599 -> AiFailure.Server
            else -> AiFailure.Rejected
        }
    }

    /**
     * The assistant text of a successful chat response. Throws [AiHttpException] for a failed
     * status, an unreadable body, or a reply the model itself refused.
     */
    fun chatText(format: AiFormat, response: AiHttpResponse): String {
        failureFor(format, response)?.let { throw AiHttpException(it) }
        val json = runCatching { JSONObject(response.body) }.getOrNull()
            ?: throw AiHttpException(AiFailure.Malformed)
        val text = when (format) {
            AiFormat.OpenAi -> {
                val choice = json.optJSONArray("choices")?.optJSONObject(0)
                    ?: throw AiHttpException(AiFailure.Malformed)
                if (choice.optString("finish_reason") == "content_filter") {
                    throw AiHttpException(AiFailure.Rejected)
                }
                textParts(choice.optJSONObject("message")?.opt("content"))
            }
            AiFormat.Anthropic -> {
                if (json.optString("stop_reason") == "refusal") {
                    throw AiHttpException(AiFailure.Rejected)
                }
                textParts(json.opt("content"))
            }
        }
        return text?.takeIf { it.isNotBlank() } ?: throw AiHttpException(AiFailure.Malformed)
    }

    /** `content` is a plain string for OpenAI chat models, or an array of typed blocks for Anthropic. */
    private fun textParts(content: Any?): String? = when (content) {
        is String -> content
        is JSONArray -> (0 until content.length()).mapNotNull { index ->
            content.optJSONObject(index)
                ?.takeIf { it.optString("type") == "text" }
                ?.optString("text")
        }.joinToString("\n").ifEmpty { null }
        else -> null
    }

    /** The `id`s of a model-list response; throws [AiHttpException] when the body is not that shape. */
    fun modelIds(format: AiFormat, body: String): List<String> {
        val json = runCatching { JSONObject(body) }.getOrNull()
            ?: throw AiHttpException(AiFailure.Malformed)
        val data = json.optJSONArray("data") ?: throw AiHttpException(AiFailure.Malformed)
        return (0 until data.length()).mapNotNull {
            data.optJSONObject(it)?.optString("id")?.takeIf(String::isNotBlank)
        }.distinct()
    }

    // endregion

    // region agent replies ----------------------------------------------------

    private const val MAX_COMMAND_CHARS = 2000
    private const val MAX_PURPOSE_CHARS = 200
    private const val MAX_SUMMARY_CHARS = 1000

    /**
     * Parses the model's reply into the next step. The model is asked for one JSON object; prose
     * or code fences around it are tolerated by extracting the outermost braces, but anything
     * that is not the agreed shape — unknown action, missing fields, unreadable characters in
     * the command — is a [AiFailure.Malformed], never a guess. A carriage return is the one
     * control character let through: it reaches the confirmation bar, which draws it visibly,
     * and every approval mode asks before such a command runs.
     */
    fun agentReply(raw: String): AgentReply {
        val json = extractJson(raw) ?: throw AiHttpException(AiFailure.Malformed)
        val obj = runCatching { JSONObject(json) }.getOrNull()
            ?: throw AiHttpException(AiFailure.Malformed)
        return when (obj.optString("action").trim()) {
            "command" -> {
                val command = obj.optString("command").trim()
                if (!isRunnableCommand(command)) throw AiHttpException(AiFailure.Malformed)
                val purpose = obj.optString("purpose").trim().ifEmpty { command }
                AgentReply.Run(AgentStep(command, AgentText.Literal(purpose.take(MAX_PURPOSE_CHARS))))
            }
            "done" -> {
                val summary = obj.optString("summary").trim()
                if (summary.isEmpty()) throw AiHttpException(AiFailure.Malformed)
                AgentReply.Finished(AgentText.Literal(summary.take(MAX_SUMMARY_CHARS)))
            }
            else -> throw AiHttpException(AiFailure.Malformed)
        }
    }

    /**
     * A command is runnable when it is one line the terminal can type: no forbidden characters
     * ([containsForbiddenCommandChars] — a newline would submit it halfway, a bidi override
     * would show a different command than the one typed) — a carriage return is let through so
     * the confirmation bar can show it — and short enough to be a command, not a payload.
     */
    private fun isRunnableCommand(command: String): Boolean =
        command.isNotEmpty() && command.length <= MAX_COMMAND_CHARS &&
            !containsForbiddenCommandChars(command)

    /** The outermost {...} of the reply; null when there is none. */
    private fun extractJson(raw: String): String? {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        return if (start >= 0 && end > start) raw.substring(start, end + 1) else null
    }

    // endregion
}
