package dev.zerotermux.ai.data

import com.sun.net.httpserver.HttpServer
import dev.zerotermux.ai.AgentContext
import dev.zerotermux.ai.AgentReply
import dev.zerotermux.ai.AgentStep
import dev.zerotermux.ai.AgentText
import dev.zerotermux.ai.AgentTurn
import dev.zerotermux.ai.AiApproval
import dev.zerotermux.ai.AiCheck
import dev.zerotermux.ai.AiConnection
import dev.zerotermux.ai.AiFailure
import dev.zerotermux.ai.AiFormat
import dev.zerotermux.ai.AiSettings
import dev.zerotermux.environment.Distribution
import dev.zerotermux.ssh.data.KeyValueStorage
import dev.zerotermux.ssh.data.PrivateKeySealer
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The real backend against a fake OpenAI-compatible server: request paths, headers and bodies
 * are recorded, and each test scripts the status/body the server answers with.
 */
class RealAiTest {

    private lateinit var server: HttpServer
    private lateinit var keys: AiKeyStore
    private lateinit var settings: MutableStateFlow<AiSettings>
    private var responder: (RecordedRequest) -> Pair<Int, String> = { 404 to "{}" }
    private val requests = CopyOnWriteArrayList<RecordedRequest>()

    data class RecordedRequest(
        val method: String,
        val path: String,
        val headers: Map<String, List<String>>,
        val body: String,
    )

    private val address get() = "http://127.0.0.1:${server.address.port}/v1"

    private fun connection(apiKeySet: Boolean = true) =
        AiConnection(AiFormat.OpenAi, address, "test-model", apiKeySet)

    private fun ai(sendContext: Boolean = true) = RealAi(keys, settings)

    @Before
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val body = exchange.requestBody.use { it.readBytes().toString(StandardCharsets.UTF_8) }
            val request = RecordedRequest(
                method = exchange.requestMethod,
                path = exchange.requestURI.path +
                    (exchange.requestURI.rawQuery?.let { "?$it" } ?: ""),
                headers = exchange.requestHeaders.mapValues { it.value.toList() },
                body = body,
            )
            requests += request
            val (status, text) = responder(request)
            val bytes = text.toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        keys = AiKeyStore(MemoryStorage(), MemorySealer())
        keys.save("sk-test-key")
        settings = MutableStateFlow(
            AiSettings(
                enabled = true,
                connection = connection(),
                sendContext = true,
                approval = AiApproval.None,
            ),
        )
    }

    @After
    fun tearDown() {
        server.stop(0)
    }

    // region check -----------------------------------------------------------

    @Test
    fun checkWithoutAKeyFailsBeforeAnyRequest() = runBlocking {
        keys.clear()
        val result = ai().check(connection())
        assertEquals(AiCheck.Failed(AiFailure.NoKey), result)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun checkTimesTheModelList() = runBlocking {
        responder = { 200 to """{"data":[{"id":"m1"}]}""" }
        val result = ai().check(connection())
        assertTrue(result is AiCheck.Reachable)
        assertEquals(1, requests.size)
        assertEquals("GET", requests[0].method)
        assertEquals("/v1/models", requests[0].path)
        assertEquals("Bearer sk-test-key", requests[0].headers["Authorization"]?.first())
    }

    @Test
    fun checkMapsHttpFailures() = runBlocking {
        responder = { 401 to """{"error":{"message":"bad key"}}""" }
        assertEquals(AiCheck.Failed(AiFailure.Unauthorized), ai().check(connection()))
        responder = { 429 to "{}" }
        assertEquals(AiCheck.Failed(AiFailure.RateLimited), ai().check(connection()))
        responder = { 200 to "<html>captive portal</html>" }
        assertEquals(AiCheck.Failed(AiFailure.Malformed), ai().check(connection()))
    }

    @Test
    fun checkOnAnUnreachableAddressFails() = runBlocking {
        val dead = AiConnection(AiFormat.OpenAi, "http://127.0.0.1:1/v1", "m", apiKeySet = true)
        assertEquals(AiCheck.Failed(AiFailure.Unreachable), ai().check(dead))
    }

    // endregion

    // region models ----------------------------------------------------------

    @Test
    fun modelsReturnsTheListedIds() = runBlocking {
        responder = { 200 to """{"data":[{"id":"a"},{"id":"b"}]}""" }
        assertEquals(listOf("a", "b"), ai().models(AiFormat.OpenAi, address))
    }

    @Test
    fun modelsIsEmptyOnFailure() = runBlocking {
        responder = { 500 to "{}" }
        assertEquals(emptyList<String>(), ai().models(AiFormat.OpenAi, address))
        keys.clear()
        assertEquals(emptyList<String>(), ai().models(AiFormat.OpenAi, address))
    }

    // endregion

    // region agent loop ------------------------------------------------------

    @Test
    fun nextWithoutAConnectionFails() = runBlocking {
        settings.value = settings.value.copy(connection = null)
        assertEquals(AgentReply.Failed(AiFailure.NoConnection), ai().next("task", emptyList(), AgentContext(null, null)))
    }

    @Test
    fun nextWithoutAKeyFails() = runBlocking {
        keys.clear()
        assertEquals(AgentReply.Failed(AiFailure.NoKey), ai().next("task", emptyList(), AgentContext(null, null)))
        assertTrue(requests.isEmpty())
    }

    @Test
    fun nextStopsAtTheStepLimit() = runBlocking {
        val history = (1..25).map {
            AgentTurn(AgentStep("ls", AgentText.Literal("list")), ran = true, output = emptyList())
        }
        val reply = ai().next("task", history, AgentContext(null, null))
        val finished = reply as AgentReply.Finished
        assertTrue(finished.summary is AgentText.Res)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun nextSendsTheTaskContextAndHistoryAsOneJsonMessage() = runBlocking {
        responder = { 200 to """{"choices":[{"message":{"content":"{\"action\":\"done\",\"summary\":\"ok\"}"}}]}""" }
        val history = listOf(
            AgentTurn(AgentStep("uname -a", AgentText.Literal("system info")), ran = true, output = listOf("Linux test 6.1")),
            AgentTurn(AgentStep("rm -rf /", AgentText.Literal("clean")), ran = false, output = emptyList()),
        )
        val reply = ai().next("show system info", history, AgentContext("debian", "/root"))
        assertEquals(AgentText.Literal("ok"), (reply as AgentReply.Finished).summary)

        assertEquals(1, requests.size)
        val request = requests[0]
        assertEquals("POST", request.method)
        assertEquals("/v1/chat/completions", request.path)
        assertEquals("Bearer sk-test-key", request.headers["Authorization"]?.first())
        val body = JSONObject(request.body)
        assertEquals("test-model", body.getString("model"))
        val messages = body.getJSONArray("messages")
        assertEquals("system", messages.getJSONObject(0).getString("role"))
        assertTrue(messages.getJSONObject(0).getString("content").isNotBlank())
        val user = messages.getJSONObject(1).getString("content")
        assertTrue(user.contains("show system info"))
        assertTrue(user.contains("system: debian"))
        assertTrue(user.contains("directory: /root"))
        assertTrue(user.contains("uname -a"))
        assertTrue(user.contains("Linux test 6.1"))
        assertTrue(user.contains("skipped by the user"))
    }

    @Test
    fun nextNamesThePackageManagerForAKnownDistribution() = runBlocking {
        responder = { 200 to """{"choices":[{"message":{"content":"{\"action\":\"done\",\"summary\":\"ok\"}"}}]}""" }
        ai().next(
            "task", emptyList(),
            AgentContext(system = "archlinux", directory = "/root", distribution = Distribution.Arch),
        )
        val user = JSONObject(requests[0].body).getJSONArray("messages").getJSONObject(1).getString("content")
        assertTrue(user.contains("- system: archlinux"))
        assertTrue(user.contains("- package manager: pacman"))
        assertTrue(user.contains("- directory: /root"))
    }

    @Test
    fun nextOmitsThePackageManagerForOtherAndUnknown() = runBlocking {
        responder = { 200 to """{"choices":[{"message":{"content":"{\"action\":\"done\",\"summary\":\"ok\"}"}}]}""" }
        ai().next("task", emptyList(), AgentContext("other", "/root", Distribution.Other))
        ai().next("task", emptyList(), AgentContext("debian", "/root"))
        assertEquals(2, requests.size)
        requests.forEach { request ->
            val user = JSONObject(request.body).getJSONArray("messages").getJSONObject(1).getString("content")
            assertTrue(!user.contains("package manager"))
        }
    }

    @Test
    fun nextOmitsTheEnvironmentWhenContextIsOff() = runBlocking {
        settings.value = settings.value.copy(sendContext = false)
        responder = { 200 to """{"choices":[{"message":{"content":"{\"action\":\"done\",\"summary\":\"ok\"}"}}]}""" }
        ai().next("task", emptyList(), AgentContext("debian", "/root"))
        val user = JSONObject(requests[0].body).getJSONArray("messages").getJSONObject(1).getString("content")
        assertTrue(!user.contains("debian") && !user.contains("/root"))
    }

    @Test
    fun nextReturnsACommandStep() = runBlocking {
        responder = { 200 to """{"choices":[{"message":{"content":"{\"action\":\"command\",\"command\":\"df -h\",\"purpose\":\"disk usage\"}"}}]}""" }
        val reply = ai().next("task", emptyList(), AgentContext(null, null))
        val run = reply as AgentReply.Run
        assertEquals(AgentStep("df -h", AgentText.Literal("disk usage")), run.step)
    }

    @Test
    fun nextMapsHttpAndParseFailures() = runBlocking {
        responder = { 500 to "{}" }
        assertEquals(AgentReply.Failed(AiFailure.Server), ai().next("t", emptyList(), AgentContext(null, null)))
        responder = { 200 to """{"choices":[{"message":{"content":"not json at all"}}]}""" }
        assertEquals(AgentReply.Failed(AiFailure.Malformed), ai().next("t", emptyList(), AgentContext(null, null)))
        responder = { 200 to """{"choices":[{"message":{"content":"{\"action\":\"done\",\"summary\":\"x\"}"}}]}""" }
        // A readable done reply is not a failure; sanity that the last responder wins.
        assertTrue(ai().next("t", emptyList(), AgentContext(null, null)) is AgentReply.Finished)
    }

    @Test
    fun nextOnAnUnreachableAddressFails() = runBlocking {
        settings.value = settings.value.copy(
            connection = AiConnection(AiFormat.OpenAi, "http://127.0.0.1:1/v1", "m", apiKeySet = true),
        )
        assertEquals(
            AgentReply.Failed(AiFailure.Unreachable),
            ai().next("t", emptyList(), AgentContext(null, null)),
        )
    }

    @Test
    fun longOutputsAreTruncatedBeforeSending() = runBlocking {
        responder = { 200 to """{"choices":[{"message":{"content":"{\"action\":\"done\",\"summary\":\"ok\"}"}}]}""" }
        val longLine = "x".repeat(600)
        val history = listOf(
            AgentTurn(
                AgentStep("cat big", AgentText.Literal("read")),
                ran = true,
                output = (1..200).map { "line $it" } + longLine,
            ),
        )
        ai().next("task", history, AgentContext(null, null))
        val user = JSONObject(requests[0].body).getJSONArray("messages").getJSONObject(1).getString("content")
        assertTrue(user.contains("[output truncated]"))
        assertTrue(!user.contains(longLine))
        assertTrue(user.contains("line 200"))
    }

    // endregion

    private class MemoryStorage : KeyValueStorage {
        private val values = mutableMapOf<String, String>()
        override fun getString(key: String): String? = values[key]
        override fun putString(key: String, value: String) {
            values[key] = value
        }
        override fun remove(key: String) {
            values.remove(key)
        }
    }

    /** Identity sealer: JVM tests have no Android Keystore; the real one is covered on device. */
    private class MemorySealer : PrivateKeySealer {
        override fun seal(plain: ByteArray): ByteArray = plain.copyOf()
        override fun open(sealed: ByteArray): ByteArray = sealed.copyOf()
    }
}
