package dev.zerotermux.plugins.data.program

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PageContribution
import dev.zerotermux.plugins.PluginCallResult
import dev.zerotermux.plugins.PluginContributions
import dev.zerotermux.plugins.PluginManifest
import dev.zerotermux.plugins.PluginPage
import dev.zerotermux.plugins.PluginPageOpen
import dev.zerotermux.plugins.PluginRequires
import dev.zerotermux.plugins.ProgramKey
import dev.zerotermux.plugins.ProgramLimits
import dev.zerotermux.plugins.ScriptFailureKind
import dev.zerotermux.plugins.data.PluginRegionRegistry
import dev.zerotermux.plugins.data.rpc.RpcCodec
import dev.zerotermux.plugins.data.rpc.RpcDecoded
import dev.zerotermux.plugins.data.rpc.RpcMessage
import dev.zerotermux.plugins.data.rpc.RpcReply
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A program process that answers the page methods the way each test scripts it. */
private class PageProgram(private val answer: PageProgram.(RpcMessage.Request) -> String?) : ProgramProcess {
    val received = CopyOnWriteArrayList<RpcMessage>()
    private var onBytes: ((ByteArray, Int, Int) -> Unit)? = null
    private var onEnded: ((Int?) -> Unit)? = null
    override val stderrTail: String get() = ""

    override fun start(onBytes: (ByteArray, Int, Int) -> Unit, onEnded: (Int?) -> Unit) {
        this.onBytes = onBytes
        this.onEnded = onEnded
    }

    override fun write(bytes: ByteArray) {
        val message = (RpcCodec.decode(String(bytes).trimEnd('\n')) as RpcDecoded.Message).message
        received += message
        if (message !is RpcMessage.Request) {
            if (message is RpcMessage.Notification && message.method == "exit") onEnded?.invoke(0)
            return
        }
        val result = when (message.method) {
            "initialize" -> """{"protocol":3}"""
            "shutdown" -> "null"
            else -> answer(message) ?: return
        }
        val line = if (result.startsWith("ERR")) {
            """{"jsonrpc":"2.0","id":${message.id},"error":${result.removePrefix("ERR")}}"""
        } else {
            """{"jsonrpc":"2.0","id":${message.id},"result":$result}"""
        }
        val out = (line + "\n").toByteArray()
        onBytes?.invoke(out, 0, out.size)
    }

    override fun closeInput() {}

    override suspend fun terminate(): IOException? {
        onEnded?.invoke(137)
        return null
    }

    fun methods() = received.mapNotNull { (it as? RpcMessage.Request)?.method ?: (it as? RpcMessage.Notification)?.method }

    fun request(method: String) = received.filterIsInstance<RpcMessage.Request>().first { it.method == method }
}

class ProgramPagesTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val key = ProgramKey("dev.example.p", 7)
    private val processes = CopyOnWriteArrayList<PageProgram>()
    private var answers: PageProgram.(RpcMessage.Request) -> String? = { "{}" }
    private var canModify = false

    private val environment = LinuxEnvironment(7, Distribution.Debian, RuntimeKind.PRoot, null, EnvironmentStatus.Running)
    private val page = PageContribution("counter", LocalizedText(mapOf("en" to "Counter")), "pages/counter.json", "", program = true)
    private val parsed = PluginPage(emptyList())

    private fun plugin() = InstalledPlugin(
        manifest = PluginManifest(
            id = key.pluginId, version = "1.0.0", minAppVersion = 1,
            name = LocalizedText(mapOf("en" to "P")), summary = LocalizedText(mapOf("en" to "")),
            description = LocalizedText(mapOf("en" to "")), developer = "d", license = "MIT",
            sourceUrl = "https://example.com", environments = null, capabilities = emptySet(),
            modifyEnvironment = canModify, requires = PluginRequires(), contributions = PluginContributions(pages = listOf(page)),
        ),
        previousVersion = null, enabled = true, environments = null,
    )

    private val instance = ProgramInstance(
        key, scope,
        launcher = { _, _ ->
            val process = PageProgram { answers(this, it) }.also { processes += it }
            ProgramLaunch(process, JSONObject().put("protocol", 3))
        },
        registry = PluginRegionRegistry(), api = object : ProgramApi {}, limits = ProgramLimits(idleStopMs = 60_000),
        catalog = dev.zerotermux.plugins.region.RegionContracts.catalog, blocker = { null },
    )

    private val pages = ProgramPages(instanceOf = { instance }, pluginOf = { plugin() })

    @After
    fun tearDown() = scope.coroutineContext[Job]!!.cancel()

    private fun open() = runBlocking { pages.open(plugin(), environment, page, parsed) }

    private fun view(): String = processes.single().request("ui/load").params.getString("view")

    private fun update(params: JSONObject) = pages.onUpdate(key, params)

    private fun code(reply: RpcReply) = (reply as RpcReply.Err).error.code

    @Test
    fun `opening a page sends ui-load with a view id and returns the program's data`() {
        answers = { """{"values":{"count":"3"},"message":"hello"}""" }
        val ready = open() as PluginPageOpen.Ready
        assertEquals("3", ready.values["count"])
        assertEquals("hello", ready.message)
        val params = processes.single().request("ui/load").params
        assertEquals("counter", params.getString("contribution"))
        assertTrue(params.getString("view").isNotEmpty())
    }

    @Test
    fun `updates for an open view reach the page in order and a closed view is refused`() = runBlocking {
        val ready = open() as PluginPageOpen.Ready
        val view = view()
        assertTrue(update(JSONObject().put("view", view).put("values", JSONObject().put("count", "1"))) is RpcReply.Ok)
        assertTrue(update(JSONObject().put("view", view).put("message", "two")) is RpcReply.Ok)
        assertEquals("1", withTimeout(2000) { ready.connection.updates.first() }.values?.get("count"))
        ready.connection.close()
        assertEquals(-32008, code(update(JSONObject().put("view", view).put("values", JSONObject()))))
        assertTrue("ui/closed" in processes.single().methods())
        assertEquals(view, (processes.single().received.last { it is RpcMessage.Notification && it.method == "ui/closed" } as RpcMessage.Notification).params.getString("view"))
        ready.connection.close()
        assertEquals(1, processes.single().methods().count { it == "ui/closed" })
    }

    @Test
    fun `an update for another plugin's view or an unknown view is -32004`() {
        open()
        val view = view()
        assertEquals(-32004, code(pages.onUpdate(ProgramKey("dev.other", 7), JSONObject().put("view", view))))
        assertEquals(-32004, code(update(JSONObject().put("view", "view-99"))))
    }

    @Test
    fun `update members are checked and an environment change needs modify-environment`() {
        open()
        val view = view()
        assertEquals(-32602, code(update(JSONObject().put("view", view).put("surprise", 1))))
        assertEquals(-32602, code(update(JSONObject().put("view", view).put("values", "not an object"))))
        val change = JSONObject().put("view", view).put("environment", JSONObject().put("name", "New"))
        assertEquals(-32001, code(update(change)))
        canModify = true
        assertTrue(update(change) is RpcReply.Ok)
    }

    @Test
    fun `a submit goes to the program as ui-event and its answer comes back as the response`() = runBlocking {
        answers = { if (it.method == "ui/event") """{"values":{"count":"0"}}""" else "{}" }
        open()
        val result = pages.send(plugin(), environment, page, mapOf("component" to "reset", "event" to "submit", "values" to emptyMap<String, Any?>()))
        assertEquals("0", ((result as PluginCallResult.Responded).response.values)?.get("count"))
        val params = processes.single().request("ui/event").params
        assertEquals("reset", params.getJSONObject("values").getString("component"))
        assertEquals("counter", params.getString("contribution"))
    }

    @Test
    fun `a refusal by the plugin is its own message and other errors are failures`() = runBlocking {
        answers = { if (it.method == "ui/event") """ERR{"code":-32050,"message":"not now"}""" else "{}" }
        open()
        val refused = pages.send(plugin(), environment, page, emptyMap()) as PluginCallResult.Responded
        assertEquals("not now", refused.response.error)
        assertEquals(false, refused.response.ok)
        answers = { """ERR{"code":-32601,"message":"method not found"}""" }
        val failed = pages.send(plugin(), environment, page, emptyMap()) as PluginCallResult.Failed
        assertEquals(ScriptFailureKind.InvalidJson, failed.kind)
    }

    @Test
    fun `a program that refuses the load fails the page without keeping the view`() {
        answers = { """ERR{"code":-32050,"message":"no data yet"}""" }
        val failed = open() as PluginPageOpen.Failed
        assertEquals("no data yet", failed.message)
        assertNull(failed.failure)
        assertEquals(-32008, code(update(JSONObject().put("view", view()))))
    }
}
