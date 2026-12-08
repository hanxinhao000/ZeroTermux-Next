package dev.zerotermux.ai.data

import dev.zerotermux.ai.AgentContext
import dev.zerotermux.ai.AgentReply
import dev.zerotermux.ai.AgentTurn
import dev.zerotermux.ai.AiCheck
import dev.zerotermux.ai.AiConnection
import dev.zerotermux.ai.AiFormat
import dev.zerotermux.environment.Distribution
import kotlinx.coroutines.flow.StateFlow

/**
 * The one assistant backend the app talks to: while the debug page's "mock data" switch is on,
 * the connection test, model list and agent steps are answered by the mocks; while it is off,
 * they go to the real service through [real]. The switch is read at call time, so flipping it
 * applies to the next request.
 */
internal class AiBackends(
    private val mockData: StateFlow<Boolean>,
    private val real: RealAi,
) {
    suspend fun check(connection: AiConnection, apiKey: String? = null): AiCheck =
        if (mockData.value) MockAiAssistant.check(connection, apiKey) else real.check(connection, apiKey)

    suspend fun models(format: AiFormat, address: String, apiKey: String? = null): List<String> =
        if (mockData.value) MockAiAssistant.models(format, address, apiKey) else real.models(format, address, apiKey)

    /**
     * One agent step. The real backend reads the live settings and sends [context]; the mock
     * scripts its answer from the task and picks package commands by [distribution] — null for
     * SSH hosts, whose system the mock does not know.
     */
    suspend fun next(
        task: String,
        history: List<AgentTurn>,
        context: AgentContext,
        distribution: Distribution?,
    ): AgentReply =
        if (mockData.value) {
            MockAiAgent.next(task, history, distribution)
        } else {
            real.next(task, history, context)
        }
}
