package io.zerotermux.next.ai.data

import io.zerotermux.next.ai.AiCheck
import io.zerotermux.next.ai.AiConnection
import io.zerotermux.next.ai.AiFailure
import io.zerotermux.next.ai.AiFormat
import kotlinx.coroutines.delay

/** Stands in for the AI service's connection test and model list until requests are sent for real. */
internal object MockAiAssistant {
    private const val THINKING_MS = 700L

    /** Tries the connection the way the real client will: a small request, timed. */
    suspend fun check(connection: AiConnection, apiKey: String? = null): AiCheck {
        delay(900)
        return if (connection.apiKeySet) AiCheck.Reachable(latencyMs = 320) else AiCheck.Failed(AiFailure.NoKey)
    }

    /** The models the service lists for this key. */
    suspend fun models(format: AiFormat, address: String, apiKey: String? = null): List<String> {
        delay(600)
        return when (format) {
            AiFormat.OpenAi -> listOf("gpt-4o", "gpt-4o-mini", "gpt-4.1", "gpt-4.1-mini")
            AiFormat.Anthropic -> listOf("claude-opus-5-5", "claude-sonnet-5-5", "claude-haiku-5-5")
        }
    }
}
