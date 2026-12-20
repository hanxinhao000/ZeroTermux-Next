package dev.zerotermux.plugins.data

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.plugins.data.js.JsAnswer
import dev.zerotermux.plugins.data.js.JsCall
import dev.zerotermux.plugins.data.js.JsLinkRunner
import dev.zerotermux.plugins.data.js.JsScript
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PluginContributions
import dev.zerotermux.plugins.PluginManifest
import dev.zerotermux.plugins.PluginRequires
import dev.zerotermux.plugins.data.rpc.RpcCodes
import dev.zerotermux.plugins.data.rpc.RpcError
import dev.zerotermux.plugins.data.rpc.RpcResult
import dev.zerotermux.plugins.region.RegionBehavior
import dev.zerotermux.plugins.region.RegionBehavior.Cancel
import dev.zerotermux.plugins.region.RegionBehavior.ModifyArgs
import dev.zerotermux.plugins.region.RegionBehavior.Observe
import dev.zerotermux.plugins.region.RegionCallOrigin
import dev.zerotermux.plugins.region.RegionDeclaration
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.region.RegionLinkForm
import dev.zerotermux.plugins.region.RegionOrder
import dev.zerotermux.plugins.region.RegionSource
import dev.zerotermux.plugins.region.SessionStreamDirection
import dev.zerotermux.plugins.region.SessionStreamDirection.Input
import dev.zerotermux.plugins.region.SessionStreamDirection.Output
import dev.zerotermux.plugins.region.StreamBudgets
import dev.zerotermux.plugins.region.StreamRewrite
import dev.zerotermux.plugins.runs.HookSkipReason
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The synchronous stream links (protocol 3, 6.9): who takes part, what each answer does to a
 * chunk, and that every fault lets the chunk through as it was.
 */
class PluginSessionStreamsTest {

    private val input = SessionStreamDirection.Input.region
    private val output = SessionStreamDirection.Output.region
    private val session = JSONObject().put("id", 12).put("environmentId", 7).put("title", JSONObject.NULL)

    private fun plugin(id: String, enabled: Boolean = true) = InstalledPlugin(
        manifest = PluginManifest(
            id = id,
            version = "1.0.0",
            minAppVersion = 5,
            name = LocalizedText(mapOf("en" to id)),
            summary = LocalizedText(mapOf("en" to "Summary")),
            description = LocalizedText(mapOf("en" to "Description")),
            developer = "Example",
            license = "Apache-2.0",
            sourceUrl = "https://example.com/source",
            environments = null,
            capabilities = emptySet(),
            requires = PluginRequires(),
            contributions = PluginContributions(),
            schema = 3,
        ),
        previousVersion = null,
        enabled = enabled,
        environments = null,
    )

    private class Runner : RegionLinkRunner {
        val answers = mutableMapOf<String, suspend (JSONObject) -> RpcResult>()
        val calls = CopyOnWriteArrayList<Pair<String, JSONObject>>()

        override suspend fun prepare(pluginId: String, environmentId: Long, region: RegionId, budgetMs: Long): HookSkipReason? = null

        override suspend fun invoke(pluginId: String, environmentId: Long, params: JSONObject): RpcResult {
            calls += pluginId to params
            return answers.getValue(pluginId)(params)
        }

        override suspend fun runScript(
            plugin: InstalledPlugin,
            environment: LinuxEnvironment,
            script: String,
            method: String,
            params: JSONObject,
        ): RpcResult = error("streams never run scripts")
    }

    private inner class Setup(vararg plugins: InstalledPlugin, budgets: StreamBudgets = StreamBudgets()) {
        val registry = PluginRegionRegistry()
        val runner = Runner()
        var list = plugins.toList()
        val streams = PluginSessionStreams(registry, { runner }, { list }, budgets, repairMode = { false })

        fun declare(pluginId: String, vararg declarations: Pair<RegionId, Set<RegionBehavior>>) {
            val result = registry.declare(
                pluginId, 0L,
                declarations.map { (region, may) -> RegionDeclaration(region, may, RegionOrder.Normal, RegionSource.Schema3, experimental = true) },
            )
            assertEquals(dev.zerotermux.plugins.region.RegionDeclareResult.Accepted, result)
        }

        fun register(pluginId: String, region: RegionId, vararg behaviors: RegionBehavior, sessions: Set<Long>? = null) {
            registry.register(pluginId, region, behaviors.toSet(), environmentId = 7, sessions = sessions)
        }

        fun rewrite(direction: SessionStreamDirection, text: String, origin: RegionCallOrigin = RegionCallOrigin.Person) =
            runBlocking { streams.rewrite(direction, 7, session, origin, 0, text.toByteArray()) }
    }

    private fun b64(text: String) = Base64.getEncoder().encodeToString(text.toByteArray())

    private fun proceed(args: JSONObject? = null) =
        RpcResult.Ok(JSONObject().put("outcome", "proceed").apply { args?.let { put("args", it) } })

    private fun rewritten(params: JSONObject, text: String) =
        proceed(JSONObject(params.getJSONObject("args").toString()).put("bytes", b64(text)))

    private fun StreamRewrite.text(): String = String((this as StreamRewrite.Bytes).bytes)

    @Test
    fun `no link means no chain and the bytes as they were`() {
        val setup = Setup(plugin("a"))
        setup.declare("a", input to setOf(Observe, ModifyArgs))
        assertFalse(setup.streams.linked(Input, 7, 12))
        assertEquals("ls\r", setup.rewrite(Input, "ls\r").text())
        assertTrue(setup.runner.calls.isEmpty())
    }

    @Test
    fun `a rewriting link changes input and the next link sees its bytes`() {
        val setup = Setup(plugin("a"), plugin("b"))
        setup.declare("a", input to setOf(ModifyArgs))
        setup.declare("b", input to setOf(ModifyArgs))
        setup.register("a", input, ModifyArgs)
        setup.register("b", input, ModifyArgs)
        setup.runner.answers["a"] = { rewritten(it, "pwd\r") }
        setup.runner.answers["b"] = { params ->
            val seen = String(Base64.getDecoder().decode(params.getJSONObject("args").getString("bytes")))
            rewritten(params, seen.uppercase())
        }
        assertTrue(setup.streams.linked(Input, 7, 12))
        val outcome = setup.rewrite(Input, "ls\r")
        assertEquals("PWD\r", outcome.text())
        assertEquals(listOf("a", "b"), (outcome as StreamRewrite.Bytes).changedBy)
        val params = setup.runner.calls.first().second
        assertEquals("session.input@1", params.getString("region"))
        assertEquals("person", params.getJSONObject("context").getString("origin"))
        assertEquals(12, params.getJSONObject("context").getLong("sessionId"))
        assertEquals(StreamBudgets().linkMs, params.getLong("deadlineMs"))
        assertEquals(1, setup.streams.counts(12).getValue("a").inputRewritten)
    }

    @Test
    fun `input can be dropped, output cannot`() {
        val setup = Setup(plugin("a"))
        setup.declare("a", input to setOf(Cancel), output to setOf(ModifyArgs))
        setup.register("a", input, Cancel)
        setup.register("a", output, ModifyArgs)
        setup.runner.answers["a"] = { RpcResult.Ok(JSONObject().put("outcome", "cancel").put("reason", "no")) }
        assertEquals(StreamRewrite.Cancelled("a"), setup.rewrite(Input, "rm -rf /\r"))
        assertEquals("text", setup.rewrite(Output, "text").text())
        assertEquals(1, setup.streams.counts(12).getValue("a").failed)
    }

    @Test
    fun `answers outside the registration or the contract let the chunk through`() {
        val setup = Setup(plugin("a"))
        setup.declare("a", input to setOf(Observe, ModifyArgs, Cancel))
        // Registered to cancel only: a rewrite is beyond it.
        setup.register("a", input, Cancel)
        setup.runner.answers["a"] = { rewritten(it, "other") }
        assertEquals("ls", setup.rewrite(Input, "ls").text())
        // Replacing a chunk is not offered at all.
        setup.runner.answers["a"] = { RpcResult.Ok(JSONObject().put("outcome", "return").put("value", JSONObject())) }
        assertEquals("ls", setup.rewrite(Input, "ls").text())
        // The session record is read-only.
        setup.register("a", input, ModifyArgs)
        setup.runner.answers["a"] = { params ->
            proceed(JSONObject(params.getJSONObject("args").toString()).put("session", JSONObject().put("id", 1).put("environmentId", 7)))
        }
        assertEquals("ls", setup.rewrite(Input, "ls").text())
        assertEquals(3, setup.streams.counts(12).getValue("a").failed)
        // Three failures in a row trip the breaker: the link drops out of the region.
        assertFalse(setup.streams.linked(Input, 7, 12))
        val calls = setup.runner.calls.size
        assertEquals("ls", setup.rewrite(Input, "ls").text())
        assertEquals(calls, setup.runner.calls.size)
    }

    @Test
    fun `bad bytes, errors and a crash let the chunk through`() {
        for (answer in listOf<suspend (JSONObject) -> RpcResult>(
            { proceed(JSONObject(it.getJSONObject("args").toString()).put("bytes", "not base64!")) },
            { RpcResult.Error(RpcError(RpcCodes.INTERNAL_ERROR, "boom")) },
            { RpcResult.Closed },
        )) {
            val setup = Setup(plugin("a"))
            setup.declare("a", input to setOf(ModifyArgs))
            setup.register("a", input, ModifyArgs)
            setup.runner.answers["a"] = answer
            assertEquals("ls", setup.rewrite(Input, "ls").text())
            assertEquals(1, setup.streams.counts(12).getValue("a").failed)
        }
    }

    @Test
    fun `a late link is let through and the next one still runs`() {
        val setup = Setup(plugin("a"), plugin("b"), budgets = StreamBudgets(linkMs = 50))
        setup.declare("a", output to setOf(ModifyArgs))
        setup.declare("b", output to setOf(ModifyArgs))
        setup.register("a", output, ModifyArgs)
        setup.register("b", output, ModifyArgs)
        setup.runner.answers["a"] = { awaitCancellation() }
        setup.runner.answers["b"] = { rewritten(it, "seen by b") }
        assertEquals("seen by b", setup.rewrite(Output, "raw").text())
        assertEquals(1, setup.streams.counts(12).getValue("a").timedOut)
        assertEquals(1L, setup.streams.latency(Output).chunks)
    }

    @Test
    fun `only program links of this environment and session that rewrite take part`() {
        val setup = Setup(plugin("a"), plugin("off", enabled = false), plugin("watch"), plugin("other"))
        setup.declare("a", input to setOf(ModifyArgs))
        setup.declare("off", input to setOf(ModifyArgs))
        setup.declare("watch", input to setOf(Observe, ModifyArgs))
        setup.declare("other", input to setOf(ModifyArgs))
        setup.register("a", input, ModifyArgs, sessions = setOf(99))
        setup.register("off", input, ModifyArgs)
        setup.register("watch", input, Observe)
        setup.registry.register("other", input, setOf(ModifyArgs), environmentId = 8)
        assertFalse(setup.streams.linked(Input, 7, 12))
        assertTrue(setup.streams.linked(Input, 7, 99))
        // A translated or static link never joins a stream: only running programs do.
        setup.registry.register("watch", input, setOf(ModifyArgs), environmentId = 7, form = RegionLinkForm.Translated)
        assertFalse(setup.streams.linked(Input, 7, 12))
    }

    @Test
    fun `a session that fell behind is bypassed until the links change`() {
        val setup = Setup(plugin("a"))
        setup.declare("a", output to setOf(ModifyArgs))
        setup.register("a", output, ModifyArgs)
        assertTrue(setup.streams.linked(Output, 7, 12))
        setup.streams.fellBehind(Output, 7, 12)
        assertFalse(setup.streams.linked(Output, 7, 12))
        assertTrue(setup.streams.linked(Output, 7, 13))
        setup.register("a", output, ModifyArgs)
        assertTrue(setup.streams.linked(Output, 7, 12))
    }

    @Test
    fun `observers are the programs observing output in the session`() {
        val setup = Setup(plugin("a"), plugin("b"), plugin("off", enabled = false))
        setup.declare("a", output to setOf(Observe))
        setup.declare("b", output to setOf(Observe, ModifyArgs))
        setup.declare("off", output to setOf(Observe))
        setup.register("a", output, Observe)
        setup.register("b", output, ModifyArgs)
        setup.register("off", output, Observe)
        assertEquals(setOf("a"), setup.streams.observers(7, 12))
        assertEquals(emptySet<String>(), setup.streams.observers(8, 12))
    }

    @Test
    fun `a plugin paused in one session is left out of that session only`() {
        val setup = Setup(plugin("a"), plugin("b"))
        setup.declare("a", output to setOf(Observe, ModifyArgs))
        setup.declare("b", output to setOf(Observe))
        setup.register("a", output, ModifyArgs)
        setup.register("b", output, Observe)
        assertTrue(setup.streams.pauseInSession("a", 12))
        assertFalse(setup.streams.pauseInSession("a", 12))
        assertFalse(setup.streams.linked(Output, 7, 12))
        assertTrue(setup.streams.linked(Output, 7, 13))
        assertEquals(setOf("b"), setup.streams.observers(7, 12))
        assertTrue(setup.streams.pauseInSession("b", 12))
        assertEquals(emptySet<String>(), setup.streams.observers(7, 12))
        assertTrue(setup.streams.resumeInSession("a", 12))
        assertTrue(setup.streams.linked(Output, 7, 12))
        setup.streams.forget(12)
        assertTrue(setup.streams.sessionPauses.value.isEmpty())
    }

    @Test
    fun `repair mode joins no stream`() {
        val registry = PluginRegionRegistry()
        val streams = PluginSessionStreams(registry, { Runner() }, { listOf(plugin("a")) }, repairMode = { true })
        registry.declare("a", 0L, listOf(RegionDeclaration(input, setOf(ModifyArgs), RegionOrder.Normal, RegionSource.Schema3, true)))
        registry.register("a", input, setOf(ModifyArgs), environmentId = 7)
        assertFalse(streams.linked(Input, 7, 12))
        assertArrayEquals(byteArrayOf(1), runBlocking { (streams.rewrite(Input, 7, session, RegionCallOrigin.Person, 0, byteArrayOf(1)) as StreamRewrite.Bytes).bytes })
    }

    // --- JS engine links ---

    private class FakeJs : JsLinkRunner {
        var answer: (JSONObject, ByteArray) -> JsCall = { _, _ -> JsCall.NotReady }
        val calls = CopyOnWriteArrayList<Triple<JsScript, JSONObject, ByteArray>>()

        override suspend fun invoke(script: JsScript, call: JSONObject, bytes: ByteArray, deadlineMs: Long): JsCall {
            calls += Triple(script, call, bytes)
            return answer(call, bytes)
        }

        override fun retain(scripts: Set<JsScript>) = Unit
    }

    private val environment7 = LinuxEnvironment(
        id = 7,
        distribution = Distribution.Debian,
        runtime = RuntimeKind.PRoot,
        storageBytes = 1_000_000_000L,
        status = EnvironmentStatus.Running,
    )

    private inner class JsSetup(vararg plugins: InstalledPlugin) {
        val registry = PluginRegionRegistry()
        val js = FakeJs()
        val logged = CopyOnWriteArrayList<String>()
        val list = plugins.toList()
        val streams = PluginSessionStreams(
            registry, { null }, { list }, StreamBudgets(), repairMode = { false },
            js = js,
            environmentOf = { id -> environment7.takeIf { it.id == id } },
            scriptLog = { plugin, line -> logged += "$plugin: $line" },
        )

        fun link(pluginId: String, region: RegionId, vararg behaviors: RegionBehavior) {
            registry.declare(pluginId, 0L, listOf(RegionDeclaration(region, behaviors.toSet(), RegionOrder.Normal, RegionSource.Schema3, experimental = true)))
            registry.register(pluginId, region, behaviors.toSet(), form = RegionLinkForm.Js("hooks/stream.js"))
        }

        fun rewrite(direction: SessionStreamDirection, text: String, environmentId: Long = 7) =
            runBlocking { streams.rewrite(direction, environmentId, session, RegionCallOrigin.Person, 0, text.toByteArray()) }
    }

    @Test
    fun `a JS link rewrites output with raw bytes in and out`() {
        val setup = JsSetup(plugin("a"))
        setup.link("a", output, ModifyArgs)
        setup.js.answer = { _, bytes ->
            JsCall.Answered(JsAnswer.Returned("proceed", String(bytes).replace("error", "ERROR").toByteArray(), null, listOf("seen")))
        }
        assertTrue(setup.streams.linked(Output, 7, 12))
        val result = setup.rewrite(Output, "an error here") as StreamRewrite.Bytes
        assertEquals("an ERROR here", String(result.bytes))
        assertEquals(listOf("a"), result.changedBy)
        val (script, call, bytes) = setup.js.calls.single()
        assertEquals(JsScript("a", "1.0.0", "hooks/stream.js"), script)
        // The chunk travels apart from the call; the session record is in it.
        assertFalse(call.getJSONObject("args").has("bytes"))
        assertEquals(12, call.getJSONObject("args").getJSONObject("session").getInt("id"))
        assertEquals("an error here", String(bytes))
        assertEquals(listOf("a: seen"), setup.logged)
        assertEquals(1, setup.streams.counts(12).getValue("a").outputRewritten)
        assertEquals(setOf(JsScript("a", "1.0.0", "hooks/stream.js")), setup.streams.jsScripts())
    }

    @Test
    fun `a JS link can drop input and passes when not ready, failing or late`() {
        val setup = JsSetup(plugin("a"))
        setup.link("a", input, ModifyArgs, Cancel)
        setup.js.answer = { _, _ -> JsCall.Answered(JsAnswer.Returned("cancel", null, "no", emptyList())) }
        assertEquals(StreamRewrite.Cancelled("a"), setup.rewrite(Input, "rm -rf /"))

        setup.js.answer = { _, _ -> JsCall.NotReady }
        assertEquals("ls", setup.rewrite(Input, "ls").text())
        setup.js.answer = { _, _ -> JsCall.Answered(JsAnswer.Failed("ReferenceError: x is not defined")) }
        assertEquals("ls", setup.rewrite(Input, "ls").text())
        setup.js.answer = { _, _ -> JsCall.Answered(JsAnswer.TimedOut()) }
        assertEquals("ls", setup.rewrite(Input, "ls").text())
        setup.js.answer = { _, _ -> JsCall.Answered(JsAnswer.Crashed) }
        assertEquals("ls", setup.rewrite(Input, "ls").text())
        val counts = setup.streams.counts(12).getValue("a")
        assertEquals(1, counts.inputCancelled)
        assertEquals(2, counts.failed)
        assertEquals(1, counts.timedOut)
        assertTrue(setup.logged.single().contains("ReferenceError"))
    }

    @Test
    fun `a JS answer outside its registration or without an outcome is a failed link`() {
        val setup = JsSetup(plugin("a"))
        setup.link("a", output, ModifyArgs)
        setup.js.answer = { _, _ -> JsCall.Answered(JsAnswer.Returned("cancel", null, null, emptyList())) }
        assertEquals("out", setup.rewrite(Output, "out").text())
        setup.js.answer = { _, _ -> JsCall.Answered(JsAnswer.Returned(null, "x".toByteArray(), null, emptyList())) }
        assertEquals("out", setup.rewrite(Output, "out").text())
        assertEquals(2, setup.streams.counts(12).getValue("a").failed)
    }

    @Test
    fun `a JS link follows the plugin's environments and enabled state`() {
        val scoped = plugin("a").copy(environments = setOf(8L))
        val setup = JsSetup(scoped, plugin("b", enabled = false))
        setup.link("a", output, ModifyArgs)
        setup.link("b", output, ModifyArgs)
        assertFalse(setup.streams.linked(Output, 7, 12))
        // An environment the app does not know: nothing says the plugin applies there.
        assertFalse(setup.streams.linked(Output, 9, 12))
        // The engine keeps the scripts of enabled plugins, whichever environments they apply to.
        assertEquals(setOf("a"), setup.streams.jsScripts().mapTo(HashSet()) { it.pluginId })
    }
}
