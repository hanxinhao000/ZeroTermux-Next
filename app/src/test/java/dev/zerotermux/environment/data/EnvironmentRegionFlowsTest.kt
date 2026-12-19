package dev.zerotermux.environment.data

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentCreation
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.OsReleaseInfo
import dev.zerotermux.environment.PluginRuntimeRef
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.InterceptDeclaration
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PluginCallResult
import dev.zerotermux.plugins.PluginContributions
import dev.zerotermux.plugins.PluginHookEvent
import dev.zerotermux.plugins.PluginManifest
import dev.zerotermux.plugins.PluginRequires
import dev.zerotermux.plugins.PluginResponse
import dev.zerotermux.plugins.data.HookScript
import dev.zerotermux.plugins.data.MemoryRegionChoiceStore
import dev.zerotermux.plugins.data.PluginLifecycleHooks
import dev.zerotermux.plugins.data.PluginRegionChains
import dev.zerotermux.plugins.data.PluginRegionRegistry
import dev.zerotermux.plugins.data.RegionLinkRunner
import dev.zerotermux.plugins.data.rpc.RpcResult
import dev.zerotermux.plugins.region.RegionBehavior
import dev.zerotermux.plugins.region.RegionBehavior.Cancel
import dev.zerotermux.plugins.region.RegionBehavior.ModifyArgs
import dev.zerotermux.plugins.region.RegionBehavior.Observe
import dev.zerotermux.plugins.region.RegionBehavior.Replace
import dev.zerotermux.plugins.region.RegionCallOrigin
import dev.zerotermux.plugins.region.RegionContracts
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.region.RegionOrder
import dev.zerotermux.plugins.region.RegionRegisterResult
import dev.zerotermux.plugins.runs.HookFailureKind
import dev.zerotermux.plugins.runs.HookTraceOutcome
import dev.zerotermux.plugins.runs.PluginHookTrace
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The three environment regions as the backend runs them: what a link may change, how a
 * cancellation comes back, when a runtime plugin replaces the host's work, and that schema 2
 * hooks keep their place innermost.
 */
class EnvironmentRegionFlowsTest {
    private val root = Files.createTempDirectory("region-flows").toFile()
    private val pluginsRoot = File(root, "plugins")
    private val dataRoot = File(root, "data")

    private val debian = LinuxEnvironment(
        id = 7,
        distribution = Distribution.Debian,
        runtime = RuntimeKind.PRoot,
        status = EnvironmentStatus.Stopped,
        osRelease = OsReleaseInfo(id = "debian"),
    )
    private val pluginEnv = debian.copy(
        runtime = RuntimeKind.Plugin,
        pluginRuntime = PluginRuntimeRef("dev.example.rt", "rt"),
    )

    private fun text(en: String) = LocalizedText(mapOf("en" to en))

    private fun plugin(id: String, region: RegionId, vararg may: RegionBehavior, hooks: Set<PluginHookEvent> = emptySet()) =
        InstalledPlugin(
            manifest = PluginManifest(
                id = id,
                version = "1.0.0",
                minAppVersion = 5,
                name = text("Plugin $id"),
                summary = text("Summary"),
                description = text("Description"),
                developer = "Example",
                license = "Apache-2.0",
                sourceUrl = "https://example.com/source",
                environments = null,
                capabilities = emptySet(),
                requires = PluginRequires(),
                contributions = PluginContributions(hooks = hooks.associateWith { "hooks/${it.wireName}.sh" }),
                schema = 3,
                intercepts = if (may.isEmpty()) emptyList() else listOf(InterceptDeclaration(region, may.toSet(), RegionOrder.Normal, experimental = false)),
            ),
            previousVersion = null,
            enabled = true,
            environments = null,
        )

    private class Runner : RegionLinkRunner {
        val programs = mutableMapOf<String, (JSONObject) -> RpcResult>()
        val log = CopyOnWriteArrayList<String>()

        override suspend fun prepare(pluginId: String, environmentId: Long, region: RegionId, budgetMs: Long) = null

        override suspend fun invoke(pluginId: String, environmentId: Long, params: JSONObject): RpcResult {
            log += "$pluginId invoke"
            return programs.getValue(pluginId)(params)
        }

        override suspend fun runScript(
            plugin: InstalledPlugin,
            environment: LinuxEnvironment,
            script: String,
            method: String,
            params: JSONObject,
        ): RpcResult = error("no scripts here")
    }

    private inner class Setup(vararg plugins: InstalledPlugin, val profiles: Set<String> = setOf("fast")) {
        val runner = Runner()
        val traces = CopyOnWriteArrayList<PluginHookTrace>()
        val work = CopyOnWriteArrayList<String>()
        val directories = OwnPluginDirectories(pluginsRoot, dataRoot) { id -> if (plugins.any { it.id == id }) "1.0.0" else null }
        private val registry = PluginRegionRegistry(choiceStore = MemoryRegionChoiceStore())
        private val chains = PluginRegionChains(
            plugins = MutableStateFlow(plugins.toList()),
            profiles = MutableStateFlow(emptyList<RuntimeProfile>()),
            hooks = PluginLifecycleHooks(
                HookScript { plugin, _, _, event, _, _, _ ->
                    work += "hook ${plugin.id} ${event.wireName}"
                    PluginCallResult.Responded(PluginResponse(ok = true))
                },
            ),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            registry = registry,
            links = runner,
            traces = { traces += it },
            repairMode = { false },
            argRules = EnvironmentRegionRules(directories) { _, id -> id in profiles }.all(),
        )
        val flows = EnvironmentRegionFlows(
            chains = chains,
            pluginName = { id -> "Plugin $id" },
            environmentOf = { debian.copy(id = it) },
            profileFor = { null },
            directories = directories,
        )

        init {
            for (plugin in plugins) {
                registry.declare(plugin.id, 0L, plugin.manifest.intercepts.map { it.toRegionDeclaration() })
                for (entry in plugin.manifest.intercepts) {
                    assertTrue(registry.register(plugin.id, entry.region, entry.may) is RegionRegisterResult.Registered)
                }
            }
        }
    }

    private fun proceed(args: JSONObject? = null) =
        RpcResult.Ok(JSONObject().put("outcome", "proceed").apply { args?.let { put("args", it) } })

    private fun cancelling(reason: String) = RpcResult.Ok(JSONObject().put("outcome", "cancel").put("reason", reason))

    private fun returning(value: JSONObject) = RpcResult.Ok(JSONObject().put("outcome", "return").put("value", value))

    private val start = RegionContracts.EnvironmentStart.id
    private val stop = RegionContracts.EnvironmentStop.id
    private val create = RegionContracts.EnvironmentCreate.id

    private fun ownDirectory(id: String): File = File(File(pluginsRoot, id), "1.0.0/bin").apply { mkdirs() }

    private fun request(name: String = "Work", profile: String? = null) = EnvironmentCreateRequest(
        Distribution.Debian, name, RuntimeKind.PRoot, null, profile, null, null,
    )

    @Test
    fun `a start link appends variables and a bind of its own directory`() = runBlocking {
        val dir = ownDirectory("dev.example.a")
        val s = Setup(plugin("dev.example.a", start, ModifyArgs))
        s.runner.programs["dev.example.a"] = { params ->
            val args = params.getJSONObject("args")
            args.getJSONObject("variables").put("EXAMPLE", "1")
            args.getJSONArray("binds").put(
                JSONObject().put("source", "/opt/zerotermux/plugins/dev.example.a/bin").put("target", "/mnt/example"),
            )
            proceed(args)
        }
        var seen: SessionAdditions.Added? = null
        val outcome = s.flows.start(RegionCallOrigin.Person, debian) { seen = it; true }
        assertEquals(EnvironmentStartOutcome.Finished(true), outcome)
        assertEquals(mapOf("EXAMPLE" to "1"), seen!!.variables)
        assertEquals(listOf(DirectoryBindOf(dir.canonicalFile.path, "/mnt/example")), seen!!.binds.map { DirectoryBindOf(File(it.host).canonicalFile.path, it.guest) })
    }

    private data class DirectoryBindOf(val host: String, val guest: String)

    @Test
    fun `a bind of another plugin's directory is refused and the start goes on without it`() = runBlocking {
        ownDirectory("dev.example.b")
        val s = Setup(plugin("dev.example.a", start, ModifyArgs), plugin("dev.example.b", start))
        s.runner.programs["dev.example.a"] = { params ->
            val args = params.getJSONObject("args")
            args.getJSONArray("binds").put(
                JSONObject().put("source", "/opt/zerotermux/plugins/dev.example.b/bin").put("target", "/mnt/x"),
            )
            proceed(args)
        }
        var seen: SessionAdditions.Added? = null
        s.flows.start(RegionCallOrigin.Person, debian) { seen = it; true }
        assertTrue(seen!!.isEmpty)
        val link = s.traces.single().links.single()
        assertEquals(HookTraceOutcome.Failed, link.outcome)
        assertEquals(HookFailureKind.InvalidOutput, link.failure!!.kind)
    }

    @Test
    fun `a cancelled start comes back as data naming the plugin and its reason and runs nothing`() = runBlocking {
        val s = Setup(plugin("dev.example.a", start, Cancel))
        s.runner.programs["dev.example.a"] = { cancelling("Battery is low") }
        val outcome = s.flows.start(RegionCallOrigin.Person, debian) { s.work += "work"; true }
        assertEquals(EnvironmentStartOutcome.Blocked("dev.example.a", "Plugin dev.example.a", "Battery is low"), outcome)
        assertTrue(s.work.isEmpty())
    }

    @Test
    fun `an AI or MCP started start does not pass through other plugins`() = runBlocking {
        val s = Setup(plugin("dev.example.a", start, Cancel))
        s.runner.programs["dev.example.a"] = { cancelling("no") }
        val outcome = s.flows.start(RegionCallOrigin.Mcp, debian) { s.work += "work"; true }
        assertEquals(EnvironmentStartOutcome.Finished(true), outcome)
        assertEquals(listOf("work"), s.work)
    }

    @Test
    fun `the runtime plugin replaces the start of its own environment only`() = runBlocking {
        val s = Setup(plugin("dev.example.rt", start, Replace))
        s.runner.programs["dev.example.rt"] = { returning(JSONObject().put("started", true)) }
        val replaced = s.flows.start(RegionCallOrigin.Person, pluginEnv) { s.work += "work"; false }
        assertEquals(EnvironmentStartOutcome.Finished(true), replaced)
        assertTrue(s.work.isEmpty())
        val other = s.flows.start(RegionCallOrigin.Person, debian) { s.work += "work"; false }
        assertEquals(EnvironmentStartOutcome.Finished(false), other)
        assertEquals(listOf("work"), s.work)
    }

    @Test
    fun `a stop is observed and a runtime plugin may carry out its own`() = runBlocking {
        val s = Setup(plugin("dev.example.rt", stop, Observe, Replace))
        s.runner.programs["dev.example.rt"] = { proceed() }
        assertEquals(false, s.flows.stop(RegionCallOrigin.Person, debian) { s.work += "stop 7" })
        assertEquals(listOf("stop 7"), s.work)

        s.work.clear()
        s.runner.programs["dev.example.rt"] = { returning(JSONObject()) }
        assertEquals(true, s.flows.stop(RegionCallOrigin.Person, pluginEnv) { s.work += "stop plugin" })
        assertTrue(s.work.isEmpty())
    }

    @Test
    fun `a create link changes the name and a profile the form offers`() = runBlocking {
        val s = Setup(plugin("dev.example.a", create, ModifyArgs))
        s.runner.programs["dev.example.a"] = { params ->
            proceed(params.getJSONObject("args").put("name", "Renamed").put("profile", "fast"))
        }
        var settled: EnvironmentCreateRequest? = null
        val created = s.flows.create(RegionCallOrigin.Person, debian.copy(id = 9), request()) { settled = it; 9 }
        assertEquals(EnvironmentCreation.Created(9), created)
        assertEquals("Renamed", settled!!.name)
        assertEquals("fast", settled!!.profileId)
    }

    @Test
    fun `an unknown profile is refused and the creation goes on as asked`() = runBlocking {
        val s = Setup(plugin("dev.example.a", create, ModifyArgs))
        s.runner.programs["dev.example.a"] = { params -> proceed(params.getJSONObject("args").put("profile", "missing")) }
        var settled: EnvironmentCreateRequest? = null
        s.flows.create(RegionCallOrigin.Person, debian.copy(id = 9), request(profile = null)) { settled = it; 9 }
        assertNull(settled!!.profileId)
        assertEquals(HookFailureKind.InvalidOutput, s.traces.single().links.single().failure!!.kind)
    }

    @Test
    fun `a cancelled create adds nothing`() = runBlocking {
        val s = Setup(plugin("dev.example.a", create, Cancel))
        s.runner.programs["dev.example.a"] = { cancelling("Not here") }
        val created = s.flows.create(RegionCallOrigin.Person, debian.copy(id = 9), request()) { s.work += "created"; 9 }
        assertEquals(EnvironmentCreation.Blocked("dev.example.a", "Plugin dev.example.a", "Not here"), created)
        assertTrue(s.work.isEmpty())
    }

    @Test
    fun `schema 2 before hooks still run innermost, once, right before the host's work`() = runBlocking {
        val s = Setup(
            plugin("dev.example.a", start, ModifyArgs),
            plugin("dev.example.old", start, hooks = setOf(PluginHookEvent.EnvironmentBeforeStart)),
        )
        s.runner.programs["dev.example.a"] = { s.work += "link"; proceed() }
        s.flows.start(RegionCallOrigin.Person, debian) { s.work += "work"; true }
        assertEquals(listOf("link", "hook dev.example.old environment.beforeStart", "work"), s.work)
    }

    @Test
    fun `the guest paths of a plugin's own directories map to host directories and nothing else does`() {
        ownDirectory("dev.example.a")
        File(dataRoot, "dev.example.a/state").mkdirs()
        val directories = OwnPluginDirectories(pluginsRoot, dataRoot) { "1.0.0" }
        assertTrue(directories.hostPath("/opt/zerotermux/plugins/dev.example.a/bin", "dev.example.a")!!.isDirectory)
        assertTrue(directories.hostPath("/var/lib/zerotermux/plugins/dev.example.a/state", "dev.example.a")!!.isDirectory)
        assertNull(directories.hostPath("/opt/zerotermux/plugins/dev.example.a/bin", "dev.example.b"))
        assertNull(directories.hostPath("/opt/zerotermux/plugins/dev.example.a/../b", "dev.example.a"))
        assertNull(directories.hostPath("/opt/zerotermux/plugins/dev.example.a//bin", "dev.example.a"))
        assertNull(directories.hostPath("/data/data/dev.zerotermux", "dev.example.a"))
        assertNull(directories.hostPath("/opt/zerotermux/plugins/dev.example.a/missing", "dev.example.a"))
    }
}
