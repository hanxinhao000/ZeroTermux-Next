package dev.zerotermux.plugins.data

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.OsReleaseInfo
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.InterceptDeclaration
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PluginCallResult
import dev.zerotermux.plugins.PluginContributions
import dev.zerotermux.plugins.PluginManifest
import dev.zerotermux.plugins.PluginRequires
import dev.zerotermux.plugins.PluginResponse
import dev.zerotermux.plugins.data.rpc.RpcResult
import dev.zerotermux.plugins.region.RegionBehavior
import dev.zerotermux.plugins.region.RegionBehavior.Cancel
import dev.zerotermux.plugins.region.RegionBehavior.ModifyArgs
import dev.zerotermux.plugins.region.RegionBehavior.Observe
import dev.zerotermux.plugins.region.CallMarkKind
import dev.zerotermux.plugins.region.RegionCallOrigin
import dev.zerotermux.plugins.region.RegionContracts
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.region.RegionOrder
import dev.zerotermux.plugins.runs.HookSkipReason
import dev.zerotermux.plugins.runs.HookTraceOutcome
import dev.zerotermux.plugins.runs.PluginHookTrace
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The session regions' reach (`PersonOpenedSessionsOnly`, plan E3): what the person opens
 * passes the links, what the AI, MCP clients and plugins open does not, and closing tells
 * the links afterwards.
 */
class PluginSessionRegionsTest {

    private val debian = LinuxEnvironment(
        id = 7,
        distribution = Distribution.Debian,
        runtime = RuntimeKind.PRoot,
        status = EnvironmentStatus.Running,
        osRelease = OsReleaseInfo(id = "debian"),
    )

    private fun plugin(id: String, vararg intercepts: InterceptDeclaration) = InstalledPlugin(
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
            intercepts = intercepts.toList(),
        ),
        previousVersion = null,
        enabled = true,
        environments = null,
    )

    private class Runner : RegionLinkRunner {
        val invoked = CopyOnWriteArrayList<JSONObject>()
        val notified = CopyOnWriteArrayList<Pair<String, JSONObject>>()
        val activated = CopyOnWriteArrayList<RegionId>()
        var answer: (JSONObject) -> RpcResult = { RpcResult.Ok(JSONObject().put("outcome", "proceed")) }

        override suspend fun prepare(pluginId: String, environmentId: Long, region: RegionId, budgetMs: Long): HookSkipReason? = null

        override suspend fun invoke(pluginId: String, environmentId: Long, params: JSONObject): RpcResult {
            invoked += params
            return answer(params)
        }

        override suspend fun runScript(
            plugin: InstalledPlugin,
            environment: LinuxEnvironment,
            script: String,
            method: String,
            params: JSONObject,
        ): RpcResult = error("no scripts here")

        override val runsScripts: Boolean get() = false

        override suspend fun activate(region: RegionId, environmentId: Long, budgetMs: Long) {
            activated += region
        }

        override fun notify(pluginId: String, environmentId: Long, method: String, params: JSONObject): Boolean {
            notified += method to params
            return true
        }
    }

    private class Setup(vararg plugins: InstalledPlugin) {
        val runner = Runner()
        val traces = CopyOnWriteArrayList<PluginHookTrace>()
        val registry = PluginRegionRegistry()
        val marks = PluginCallMarks()
        val chains = PluginRegionChains(
            marks = marks,
            plugins = MutableStateFlow(plugins.toList()),
            profiles = MutableStateFlow(emptyList()),
            hooks = PluginLifecycleHooks(HookScript { _, _, _, _, _, _, _ -> PluginCallResult.Responded(PluginResponse(ok = true)) }),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            registry = registry,
            links = runner,
            traces = { traces += it },
            repairMode = { false },
        )

        fun register(pluginId: String, region: RegionId, vararg behaviors: RegionBehavior) {
            // Programs register after their handshake, against the declarations the chain loaded.
            chains.refresh()
            registry.register(pluginId, region, behaviors.toSet(), environmentId = 7)
        }
    }

    private fun openArgs() = JSONObject()
        .put(
            "environment",
            JSONObject().put("id", 7).put("name", "Debian").put("runtime", "proot").put("root", true)
                .put("os", JSONObject().put("id", "debian").put("idLike", JSONArray()).put("versionId", JSONObject.NULL)),
        )
        .put("command", JSONArray(listOf("/bin/bash", "-l")))
        .put("workingDirectory", JSONObject.NULL)
        .put("variables", JSONObject().put("HOME", "/root"))
        .put("title", JSONObject.NULL)

    private fun open(setup: Setup, origin: RegionCallOrigin): Pair<RegionCallResult, JSONObject?> {
        var ran: JSONObject? = null
        val result = runBlocking {
            setup.chains.call(RegionCall(RegionContracts.SessionOpen.id, debian, origin, openArgs(), sessionId = 12)) { args ->
                ran = args
                JSONObject().put("session", JSONObject().put("id", 12).put("environmentId", 7))
            }
        }
        return result to ran
    }

    private val opener = plugin(
        "dev.example.open",
        InterceptDeclaration(RegionContracts.SessionOpen.id, setOf(Observe, ModifyArgs), RegionOrder.Normal, experimental = false),
        InterceptDeclaration(RegionContracts.SessionClose.id, setOf(Observe), RegionOrder.Normal, experimental = false),
    )

    @Test
    fun `the person's open passes the links and may change the start`() {
        val setup = Setup(opener)
        setup.register(opener.id, RegionContracts.SessionOpen.id, ModifyArgs)
        setup.runner.answer = { params ->
            val args = params.getJSONObject("args")
            RpcResult.Ok(
                JSONObject().put("outcome", "proceed")
                    .put("args", JSONObject(args.toString()).put("workingDirectory", "/srv").put("title", "work")),
            )
        }
        for (origin in listOf(RegionCallOrigin.Person, RegionCallOrigin.Remote)) {
            val (result, ran) = open(setup, origin)
            assertTrue(result is RegionCallResult.Completed)
            assertEquals("/srv", ran?.getString("workingDirectory"))
            assertEquals("work", ran?.getString("title"))
        }
        assertEquals(listOf("person", "remote"), setup.runner.invoked.map { it.getJSONObject("context").getString("origin") })
        assertTrue(RegionContracts.SessionOpen.id in setup.runner.activated)
    }

    @Test
    fun `a cancelled open says who stopped it and why, for the terminal to show`() {
        val canceller = plugin(
            "dev.example.cancel",
            InterceptDeclaration(RegionContracts.SessionOpen.id, setOf(Cancel), RegionOrder.Normal, experimental = false),
        )
        val setup = Setup(canceller)
        setup.register(canceller.id, RegionContracts.SessionOpen.id, Cancel)
        setup.runner.answer = { RpcResult.Ok(JSONObject().put("outcome", "cancel").put("reason", "Not today")) }
        val (result, ran) = open(setup, RegionCallOrigin.Person)
        assertTrue(result is RegionCallResult.Cancelled)
        assertEquals(null, ran)
        val mark = setup.marks.marks.value.single()
        assertEquals(CallMarkKind.Blocked, mark.kind)
        assertEquals(listOf(canceller.id), mark.plugins)
        assertEquals("Not today", mark.reason)
        assertEquals(12L, mark.sessionId)
        // The retry opens again: a call nobody stops clears the mark.
        setup.runner.answer = { RpcResult.Ok(JSONObject().put("outcome", "proceed")) }
        open(setup, RegionCallOrigin.Person)
        assertTrue(setup.marks.marks.value.isEmpty())
    }

    @Test
    fun `opens the AI, MCP clients and plugins make never meet a link`() {
        val setup = Setup(opener)
        setup.register(opener.id, RegionContracts.SessionOpen.id, ModifyArgs)
        setup.runner.answer = { error("no link may see this open") }
        for (origin in listOf(RegionCallOrigin.Ai, RegionCallOrigin.Mcp, RegionCallOrigin.Plugin)) {
            val (result, ran) = open(setup, origin)
            assertTrue(result is RegionCallResult.Completed)
            assertEquals("/bin/bash", ran?.getJSONArray("command")?.getString(0))
        }
        assertTrue(setup.runner.invoked.isEmpty())
        assertTrue(setup.runner.activated.none { it == RegionContracts.SessionOpen.id })
    }

    @Test
    fun `closing tells the observing programs afterwards`() {
        val setup = Setup(opener)
        setup.register(opener.id, RegionContracts.SessionClose.id, Observe)
        val session = JSONObject().put("session", JSONObject().put("id", 12).put("environmentId", 7).put("title", JSONObject.NULL))
        setup.chains.notify(RegionCall(RegionContracts.SessionClose.id, debian, RegionCallOrigin.Ai, session, sessionId = 12))
        setup.chains.notify(RegionCall(RegionContracts.SessionClose.id, debian, RegionCallOrigin.Person, session, sessionId = 12))
        runBlocking { withTimeout(5_000) { while (setup.traces.none { it.region == RegionContracts.SessionClose.id }) delay(5) } }
        val (method, params) = setup.runner.notified.single()
        assertEquals("region/notify", method)
        assertEquals("session.close@1", params.getString("region"))
        assertEquals("after", params.getString("phase"))
        assertEquals(12, params.getJSONObject("args").getJSONObject("session").getLong("id"))
        val trace = setup.traces.single { it.region == RegionContracts.SessionClose.id }
        assertEquals(HookTraceOutcome.Observe, trace.links.single().outcome)
        assertEquals("person", trace.origin)
    }

    private companion object {
        val DEBIAN = LinuxEnvironment(
            id = 7,
            distribution = Distribution.Debian,
            runtime = RuntimeKind.PRoot,
            status = EnvironmentStatus.Running,
            osRelease = OsReleaseInfo(id = "debian"),
        )
    }
}
