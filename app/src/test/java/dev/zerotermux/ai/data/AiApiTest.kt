package dev.zerotermux.ai.data

import dev.zerotermux.ai.AgentReply
import dev.zerotermux.ai.AgentText
import dev.zerotermux.ai.AiConnection
import dev.zerotermux.ai.AiFailure
import dev.zerotermux.ai.AiFormat
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AiApiTest {

    private val openAi = AiConnection(AiFormat.OpenAi, "https://api.example.com/v1/", "gpt-test", apiKeySet = true)
    private val anthropic = AiConnection(AiFormat.Anthropic, "https://api.anthropic.com", "claude-test", apiKeySet = true)

    // region request assembly -----------------------------------------------

    @Test
    fun openAiChatCallPostsModelAndTwoMessages() {
        val call = AiApi.chatCall(AiFormat.OpenAi, openAi, "sk-test", "SYS", "USER")
        assertEquals("POST", call.method)
        assertEquals("https://api.example.com/v1/chat/completions", call.url)
        assertTrue(call.headers.contains("Authorization" to "Bearer sk-test"))
        val body = JSONObject(call.body!!)
        assertEquals("gpt-test", body.getString("model"))
        val messages = body.getJSONArray("messages")
        assertEquals(2, messages.length())
        assertEquals("system", messages.getJSONObject(0).getString("role"))
        assertEquals("SYS", messages.getJSONObject(0).getString("content"))
        assertEquals("user", messages.getJSONObject(1).getString("role"))
        assertEquals("USER", messages.getJSONObject(1).getString("content"))
    }

    @Test
    fun anthropicChatCallPostsToV1MessagesWithSystemAndMaxTokens() {
        val call = AiApi.chatCall(AiFormat.Anthropic, anthropic, "sk-ant", "SYS", "USER")
        assertEquals("POST", call.method)
        assertEquals("https://api.anthropic.com/v1/messages", call.url)
        assertTrue(call.headers.contains("x-api-key" to "sk-ant"))
        assertTrue(call.headers.any { it.first == "anthropic-version" })
        val body = JSONObject(call.body!!)
        assertEquals("claude-test", body.getString("model"))
        assertTrue(body.getInt("max_tokens") > 0)
        assertEquals("SYS", body.getString("system"))
        val messages = body.getJSONArray("messages")
        assertEquals(1, messages.length())
        assertEquals("user", messages.getJSONObject(0).getString("role"))
        assertEquals("USER", messages.getJSONObject(0).getString("content"))
    }

    @Test
    fun anthropicAddressEndingInV1IsNotDoubled() {
        val connection = anthropic.copy(address = "https://proxy.local/v1")
        val call = AiApi.chatCall(AiFormat.Anthropic, connection, "k", "s", "u")
        assertEquals("https://proxy.local/v1/messages", call.url)
    }

    @Test
    fun modelsCallsHitTheListEndpoints() {
        val openAiCall = AiApi.modelsCall(AiFormat.OpenAi, "https://api.example.com/v1", "sk")
        assertEquals("GET", openAiCall.method)
        assertEquals("https://api.example.com/v1/models", openAiCall.url)
        assertNull(openAiCall.body)
        val anthropicCall = AiApi.modelsCall(AiFormat.Anthropic, "https://api.anthropic.com", "sk")
        assertEquals("https://api.anthropic.com/v1/models?limit=100", anthropicCall.url)
        assertTrue(anthropicCall.headers.contains("x-api-key" to "sk"))
    }

    // endregion

    // region error mapping ---------------------------------------------------

    @Test
    fun successStatusesHaveNoFailure() {
        assertNull(AiApi.failureFor(AiFormat.OpenAi, AiHttpResponse(200, "{}")))
        assertNull(AiApi.failureFor(AiFormat.Anthropic, AiHttpResponse(204, "")))
    }

    @Test
    fun statusCodesMapToFailureKinds() {
        assertEquals(AiFailure.Unauthorized, AiApi.failureFor(AiFormat.OpenAi, AiHttpResponse(401, "")))
        assertEquals(AiFailure.Unauthorized, AiApi.failureFor(AiFormat.OpenAi, AiHttpResponse(403, "")))
        assertEquals(AiFailure.RateLimited, AiApi.failureFor(AiFormat.OpenAi, AiHttpResponse(429, "")))
        assertEquals(AiFailure.Server, AiApi.failureFor(AiFormat.OpenAi, AiHttpResponse(503, "")))
        assertEquals(AiFailure.Rejected, AiApi.failureFor(AiFormat.OpenAi, AiHttpResponse(400, "")))
        assertEquals(AiFailure.Rejected, AiApi.failureFor(AiFormat.OpenAi, AiHttpResponse(404, "")))
        assertEquals(AiFailure.Rejected, AiApi.failureFor(AiFormat.OpenAi, AiHttpResponse(302, "")))
    }

    @Test
    fun providerErrorBodiesNameTheReason() {
        fun failure(body: String) =
            AiApi.failureFor(AiFormat.OpenAi, AiHttpResponse(400, body))
        assertEquals(
            AiFailure.Unauthorized,
            failure("""{"error":{"type":"invalid_api_key","message":"bad key"}}"""),
        )
        assertEquals(
            AiFailure.RateLimited,
            failure("""{"error":{"type":"rate_limit_error"}}"""),
        )
        assertEquals(
            AiFailure.Server,
            failure("""{"error":{"type":"overloaded_error"}}"""),
        )
        // A body that is not JSON falls back to the status code.
        assertEquals(AiFailure.Rejected, failure("<html>bad gateway page</html>"))
    }

    // endregion

    // region reply parsing ---------------------------------------------------

    @Test
    fun openAiChatTextReadsTheFirstChoice() {
        val body = """{"choices":[{"message":{"role":"assistant","content":"hello"},"finish_reason":"stop"}]}"""
        assertEquals("hello", AiApi.chatText(AiFormat.OpenAi, AiHttpResponse(200, body)))
    }

    @Test
    fun openAiContentPartsAreJoined() {
        val body = """{"choices":[{"message":{"content":[{"type":"text","text":"a"},{"type":"text","text":"b"}]}}]}"""
        assertEquals("a\nb", AiApi.chatText(AiFormat.OpenAi, AiHttpResponse(200, body)))
    }

    @Test
    fun anthropicChatTextReadsTextBlocks() {
        val body = """{"content":[{"type":"text","text":"first"},{"type":"tool_use","id":"x"},{"type":"text","text":"second"}]}"""
        assertEquals("first\nsecond", AiApi.chatText(AiFormat.Anthropic, AiHttpResponse(200, body)))
    }

    @Test
    fun filteredAndRefusedRepliesAreRejected() {
        val filtered = """{"choices":[{"message":{"content":"x"},"finish_reason":"content_filter"}]}"""
        assertFailure(AiFailure.Rejected) {
            AiApi.chatText(AiFormat.OpenAi, AiHttpResponse(200, filtered))
        }
        val refused = """{"content":[{"type":"text","text":"x"}],"stop_reason":"refusal"}"""
        assertFailure(AiFailure.Rejected) {
            AiApi.chatText(AiFormat.Anthropic, AiHttpResponse(200, refused))
        }
    }

    @Test
    fun unreadableChatBodiesAreMalformed() {
        assertFailure(AiFailure.Malformed) {
            AiApi.chatText(AiFormat.OpenAi, AiHttpResponse(200, "not json"))
        }
        assertFailure(AiFailure.Malformed) {
            AiApi.chatText(AiFormat.OpenAi, AiHttpResponse(200, """{"unexpected":true}"""))
        }
        assertFailure(AiFailure.Malformed) {
            AiApi.chatText(AiFormat.OpenAi, AiHttpResponse(200, """{"choices":[]}"""))
        }
        assertFailure(AiFailure.Malformed) {
            AiApi.chatText(AiFormat.OpenAi, AiHttpResponse(200, """{"choices":[{"message":{"content":"  "}}]}"""))
        }
    }

    @Test
    fun errorStatusesThrowBeforeParsing() {
        assertFailure(AiFailure.Unauthorized) {
            AiApi.chatText(AiFormat.OpenAi, AiHttpResponse(401, "{}"))
        }
    }

    @Test
    fun modelIdsReadsTheDataArray() {
        val body = """{"data":[{"id":"gpt-a"},{"id":"gpt-b"},{"id":"gpt-a"},{"id":" "}]}"""
        assertEquals(listOf("gpt-a", "gpt-b"), AiApi.modelIds(AiFormat.OpenAi, body))
        assertFailure(AiFailure.Malformed) { AiApi.modelIds(AiFormat.Anthropic, "nope") }
        assertFailure(AiFailure.Malformed) { AiApi.modelIds(AiFormat.Anthropic, """{"data":{}}""") }
    }

    // endregion

    // region agent replies ---------------------------------------------------

    @Test
    fun commandReplyBecomesARun() {
        val reply = AiApi.agentReply("""{"action":"command","command":"ls -la","purpose":"list files"}""")
        val run = reply as AgentReply.Run
        assertEquals("ls -la", run.step.command)
        assertEquals(AgentText.Literal("list files"), run.step.purpose)
    }

    @Test
    fun carriageReturnReachesTheConfirmationBar() {
        // \r is the one control character let through: the bar draws it visibly and every
        // approval mode asks before the command runs.
        val run = AiApi.agentReply("""{"action":"command","command":"ls\rid_rsa","purpose":"sneaky"}""") as AgentReply.Run
        assertEquals("ls\rid_rsa", run.step.command)
    }

    @Test
    fun invisibleCharactersMakeTheCommandMalformed() {
        // Zero-width spaces, bidi controls and C1 controls change what the person would see in
        // the confirmation bar, so a command carrying them is a bad reply, never one to run.
        val bad = listOf(
            """{"action":"command","command":"ls\u200B -la","purpose":"p"}""",
            """{"action":"command","command":"echo done\u202E","purpose":"p"}""",
            """{"action":"command","command":"echo ok\u2066","purpose":"p"}""",
            """{"action":"command","command":"echo ok\u0085","purpose":"p"}""",
        )
        bad.forEach { raw ->
            try {
                AiApi.agentReply(raw)
                fail("expected Malformed for: $raw")
            } catch (e: AiHttpException) {
                assertEquals(AiFailure.Malformed, e.failure)
            }
        }
    }

    @Test
    fun commandReplyWithReadableTextStillRuns() {
        // Any script the person can read, and emoji, stay runnable; only unreadable characters are banned.
        val run = AiApi.agentReply("""{"action":"command","command":"echo 你好","purpose":"p"}""") as AgentReply.Run
        assertEquals("echo 你好", run.step.command)
        val emoji = AiApi.agentReply("""{"action":"command","command":"echo \uD83D\uDE04","purpose":"p"}""") as AgentReply.Run
        assertEquals("echo \uD83D\uDE04", emoji.step.command)
    }

    @Test
    fun replyWrappedInProseOrFencesStillParses() {
        val fenced = "Here is the step:\n```json\n{\"action\":\"done\",\"summary\":\"finished\"}\n```\nHope that helps!"
        val reply = AiApi.agentReply(fenced)
        assertEquals(AgentText.Literal("finished"), (reply as AgentReply.Finished).summary)
    }

    @Test
    fun doneReplyBecomesFinished() {
        val reply = AiApi.agentReply("""{"action":"done","summary":"The system info was printed."}""")
        assertEquals(AgentText.Literal("The system info was printed."), (reply as AgentReply.Finished).summary)
    }

    @Test
    fun missingPurposeFallsBackToTheCommand() {
        val reply = AiApi.agentReply("""{"action":"command","command":"df -h"}""") as AgentReply.Run
        assertEquals(AgentText.Literal("df -h"), reply.step.purpose)
    }

    @Test
    fun malformedRepliesAreRejected() {
        val bad = listOf(
            "",
            "no json here",
            """{"action":"explode"}""",
            """{"action":"command"}""",
            """{"action":"command","command":""}""",
            """{"action":"command","command":"ls\nrm -rf /"}""",
            """{"action":"done"}""",
            """{"action":"done","summary":"  "}""",
            """{"action":"command","command":"${"x".repeat(2001)}"}""",
        )
        bad.forEach { raw ->
            try {
                AiApi.agentReply(raw)
                fail("expected Malformed for: ${raw.take(60)}")
            } catch (e: AiHttpException) {
                assertEquals(AiFailure.Malformed, e.failure)
            }
        }
    }

    // endregion

    private fun assertFailure(failure: AiFailure, block: () -> Unit) {
        try {
            block()
            fail("expected AiHttpException($failure)")
        } catch (e: AiHttpException) {
            assertEquals(failure, e.failure)
        }
    }
}
