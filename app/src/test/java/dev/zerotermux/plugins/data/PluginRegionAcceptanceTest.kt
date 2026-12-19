package dev.zerotermux.plugins.data

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.OsReleaseInfo
import dev.zerotermux.environment.PluginRuntimeRef
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.data.environmentJson
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.InterceptDeclaration
import dev.zerotermux.plugins.InterceptPhase
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PluginCallResult
import dev.zerotermux.plugins.PluginContributions
import dev.zerotermux.plugins.PluginHookEvent
import dev.zerotermux.plugins.PluginManifest
import dev.zerotermux.plugins.PluginRequires
import dev.zerotermux.plugins.PluginResponse
import dev.zerotermux.plugins.PluginSessionContext
import dev.zerotermux.plugins.data.rpc.RpcCodes
import dev.zerotermux.plugins.data.rpc.RpcError
import dev.zerotermux.plugins.data.rpc.RpcReply
import dev.zerotermux.plugins.data.rpc.RpcResult
import dev.zerotermux.plugins.region.RegionBehavior
import dev.zerotermux.plugins.region.RegionBehavior.Cancel
import dev.zerotermux.plugins.region.RegionBehavior.ModifyArgs
import dev.zerotermux.plugins.region.RegionBehavior.ModifyResult
import dev.zerotermux.plugins.region.RegionBehavior.Observe
import dev.zerotermux.plugins.region.RegionBehavior.Replace
import dev.zerotermux.plugins.region.RegionBehaviorTerms
import dev.zerotermux.plugins.region.RegionBudgets
import dev.zerotermux.plugins.region.RegionCallOrigin
import dev.zerotermux.plugins.region.RegionCatalog
import dev.zerotermux.plugins.region.RegionCategory
import dev.zerotermux.plugins.region.RegionChoices
import dev.zerotermux.plugins.region.RegionContract
import dev.zerotermux.plugins.region.RegionContracts
import dev.zerotermux.plugins.region.RegionField
import dev.zerotermux.plugins.region.RegionFieldAccess
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.region.RegionOrder
import dev.zerotermux.plugins.region.RegionRegisterResult
import dev.zerotermux.plugins.region.RegionSensitivity
import dev.zerotermux.plugins.region.RegionType
import dev.zerotermux.plugins.runs.HookFailureKind
import dev.zerotermux.plugins.runs.HookFinalStatus
import dev.zerotermux.plugins.runs.HookSkipReason
import dev.zerotermux.plugins.runs.HookTraceLink
import dev.zerotermux.plugins.runs.HookTraceOutcome
import dev.zerotermux.plugins.runs.PluginHookTrace
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The phase 3 acceptance tests: schema 2 and schema 3 plugins installed together in the same
 * regions, the conflicts the first tests left open, and one injected fault of every kind in
 * every blocking region. Everything runs on the JVM with fake programs, scripts and hooks.
 */
class PluginRegionAcceptanceTest {

    // region Fixtures

    /** A blocking region offering every behavior, with a modifiable argument and result. */
    private val probe = RegionContract(
        id = RegionId("test.probe", 1),
        category = RegionCategory.Blocking,
        experimental = false,
        behaviors = RegionBehavior.entries.associateWith { RegionBehaviorTerms(RegionSensitivity.Normal) },
        args = listOf(
            RegionField("name", RegionType.Text, "Modifiable.", access = RegionFieldAccess.Modifiable),
            RegionField("tags", RegionType.ListOf(RegionType.Text), "Append-only.", access = RegionFieldAccess.AppendOnly),
            RegionField("fixed", RegionType.Text, "Read-only."),
        ),
        result = listOf(
            RegionField("value", RegionType.Text, "Modifiable.", access = RegionFieldAccess.Modifiable),
        ),
        invariants = emptyList(),
    )
    private val probeId = probe.id
    private val catalog = RegionCatalog(RegionContracts.catalog.contracts + probe)

    private val debian = LinuxEnvironment(
        id = 7,
        distribution = Distribution.Debian,
        runtime = RuntimeKind.PRoot,
        status = EnvironmentStatus.Stopped,
        osRelease = OsReleaseInfo(id = "debian"),
    )
    private val ownRuntime = debian.copy(runtime = RuntimeKind.Plugin, pluginRuntime = PluginRuntimeRef("rt", "rt"))

    private fun text(en: String) = LocalizedText(mapOf("en" to en))

    private val allHooks = PluginHookEvent.entries.toSet()

    private fun plugin(
        id: String,
        schema: Int = 3,
        intercepts: List<InterceptDeclaration> = emptyList(),
        hooks: Set<PluginHookEvent> = emptySet(),
    ) = InstalledPlugin(
        manifest = PluginManifest(
            id = id,
            version = "1.0.0",
            minAppVersion = 5,
            name = text(id),
            summary = text("Summary"),
            description = text("Description"),
            developer = "Example",
            license = "Apache-2.0",
            sourceUrl = "https://example.com/source",
            environments = null,
            capabilities = emptySet(),
            requires = PluginRequires(),
            contributions = PluginContributions(hooks = hooks.associateWith { "hooks/${it.wireName}.sh" }),
            schema = schema,
            intercepts = intercepts,
        ),
        previousVersion = null,
        enabled = true,
        environments = null,
    )

    private fun legacy(id: String = "legacy") = plugin(id, schema = 2, hooks = allHooks)

    private fun program(on: RegionId, vararg may: RegionBehavior, order: RegionOrder = RegionOrder.Normal) =
        InterceptDeclaration(on, may.toSet(), order, experimental = false)

    private fun script(on: RegionId, vararg may: RegionBehavior, phases: List<InterceptPhase> = listOf(InterceptPhase.Before)) =
        InterceptDeclaration(on, may.toSet(), RegionOrder.Normal, experimental = false, script = "intercept.sh", phases = phases)

    /** Fake programs and scripts; what they do is set per test. Every contact is logged into [events]. */
    private class Runner(private val events: MutableList<String>) : RegionLinkRunner {
        lateinit var chains: PluginRegionChains
        val programs = mutableMapOf<String, suspend Runner.(JSONObject) -> RpcResult>()
        val scripts = mutableMapOf<String, suspend Runner.(String, JSONObject) -> RpcResult>()
        val cancelled = CopyOnWriteArrayList<String>()

        override suspend fun prepare(pluginId: String, environmentId: Long, region: RegionId, budgetMs: Long) = null

        override suspend fun invoke(pluginId: String, environmentId: Long, params: JSONObject): RpcResult {
            events += "link $pluginId"
            try {
                return programs.getValue(pluginId).invoke(this, params)
            } catch (e: CancellationException) {
                cancelled += pluginId
                throw e
            }
        }

        override suspend fun runScript(
            plugin: InstalledPlugin,
            environment: LinuxEnvironment,
            script: String,
            method: String,
            params: JSONObject,
        ): RpcResult {
            events += "link ${plugin.id} $method"
            return scripts.getValue(plugin.id).invoke(this, method, params)
        }

        /** What a program does to run the rest of the chain: `hook/next` through the executor. */
        suspend fun next(pluginId: String, params: JSONObject, args: JSONObject? = null): RpcReply =
            chains.onHookNext(
                pluginId, 7,
                JSONObject().put("invocation", params.getString("invocation")).apply { args?.let { put("args", it) } },
            )
    }

    private inner class Rig(
        vararg plugins: InstalledPlugin,
        budgets: RegionBudgets = RegionBudgets(),
        choices: RegionChoices = RegionChoices(),
        installedAt: Map<String, Long> = emptyMap(),
        val breaker: PluginRegionBreaker = PluginRegionBreaker(null, { 0L }, {}) { _, _ -> },
    ) {
        /** Links, hooks and the host's work in the order they happened. */
        val events = CopyOnWriteArrayList<String>()
        val runner = Runner(events)
        val traces = CopyOnWriteArrayList<PluginHookTrace>()

        /** Plugins whose hooks fail (an `ok: false` answer) instead of succeeding. */
        val failingHooks = ConcurrentHashMap.newKeySet<String>()
        val implemented = CopyOnWriteArrayList<JSONObject>()
        val registry = PluginRegionRegistry(catalog, MemoryRegionChoiceStore(choices))
        val chains = PluginRegionChains(
            plugins = MutableStateFlow(plugins.toList()),
            profiles = MutableStateFlow(emptyList()),
            hooks = PluginLifecycleHooks(
                HookScript { plugin, _, _, event, _, _, _ ->
                    events += "hook ${plugin.id} ${event.wireName}"
                    PluginCallResult.Responded(PluginResponse(ok = plugin.id !in failingHooks))
                },
            ),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            registry = registry,
            links = runner,
            traces = { traces += it },
            breaker = breaker,
            budgets = budgets,
            installedAt = { installedAt[it.id] ?: 0L },
            catalog = catalog,
            repairMode = { false },
        )

        init {
            runner.chains = chains
            for (plugin in plugins) {
                registry.declare(plugin.id, installedAt[plugin.id] ?: 0L, plugin.manifest.intercepts.map { it.toRegionDeclaration() })
                for (entry in plugin.manifest.intercepts.filter { it.script == null }) {
                    assertTrue(registry.register(plugin.id, entry.region, entry.may, environmentId = 7) is RegionRegisterResult.Registered)
                }
            }
        }

        suspend fun run(
            region: RegionId,
            args: JSONObject,
            origin: RegionCallOrigin = RegionCallOrigin.Person,
            environment: LinuxEnvironment = debian,
            sessionId: Long? = null,
            implementation: suspend (JSONObject) -> JSONObject = { events += "impl"; implemented += it; JSONObject().put("value", "host") },
        ): RegionCallResult = chains.call(RegionCall(region, environment, origin, args, sessionId), implementation)

        suspend fun probe(origin: RegionCallOrigin = RegionCallOrigin.Person, implementation: (suspend (JSONObject) -> JSONObject)? = null) =
            if (implementation == null) run(probeId, probeArgs(), origin) else run(probeId, probeArgs(), origin, implementation = implementation)

        val trace: PluginHookTrace get() = traces.last()

        fun link(plugin: String, trace: PluginHookTrace = this.trace): HookTraceLink = trace.links.single { it.plugin == plugin }

        /** What the old hooks and the host's work did, leaving the new links out of the order. */
        fun legacySequence(id: String = "legacy") = events.filter { it.startsWith("hook $id") || it == "impl" }

        suspend fun awaitEvent(event: String) = withTimeout(5_000) { while (event !in events) delay(5) }
    }

    private fun probeArgs(name: String = "n", tags: List<String> = listOf("0"), fixed: String = "f") =
        JSONObject().put("name", name).put("tags", JSONArray(tags)).put("fixed", fixed)

    private fun proceed(args: JSONObject? = null) =
        RpcResult.Ok(JSONObject().put("outcome", "proceed").apply { args?.let { put("args", it) } })

    private fun returning(value: String) =
        RpcResult.Ok(JSONObject().put("outcome", "return").put("value", JSONObject().put("value", value)))

    private fun cancelling(reason: String) = RpcResult.Ok(JSONObject().put("outcome", "cancel").put("reason", reason))

    private fun RpcReply.result(): JSONObject = ((this as RpcReply.Ok).result as JSONObject).getJSONObject("result")

    private fun completed(result: RegionCallResult) = result as RegionCallResult.Completed

    /** A blocking environment or session region, with one valid call of it and what a link may do to it. */
    private class Target(
        val label: String,
        val region: RegionId,
        val args: () -> JSONObject,
        /** A change a modify-arguments link may make; null where the region has none. */
        val modifies: ((JSONObject) -> Unit)?,
        /** A change that breaks the contract (a read-only field); null where no behavior changes arguments. */
        val breach: ((JSONObject) -> Unit)?,
        /** The schema 2 hook that runs before the host's work, if there is one. */
        val before: PluginHookEvent?,
        /** The schema 2 hook the backend fires once the work has completed, if there is one. */
        val after: PluginHookEvent?,
        val sessionId: Long? = null,
        val session: PluginSessionContext? = null,
    ) {
        val behaviors: Set<RegionBehavior> = if (modifies != null) setOf(Observe, ModifyArgs) else setOf(Observe)
    }

    private val env get() = environmentJson(debian, null)

    private val targets = listOf(
        Target(
            "environment.create",
            RegionContracts.EnvironmentCreate.id,
            { JSONObject().put("name", "Work").put("distribution", "debian").put("runtime", "proot") },
            { it.put("name", "Renamed") },
            { it.put("distribution", "arch") },
            before = null,
            after = PluginHookEvent.EnvironmentCreated,
        ),
        Target(
            "environment.start",
            RegionContracts.EnvironmentStart.id,
            { JSONObject().put("environment", env).put("variables", JSONObject()).put("binds", JSONArray()) },
            { it.getJSONObject("variables").put("EXAMPLE", "1") },
            { it.getJSONObject("environment").put("name", "other") },
            before = PluginHookEvent.EnvironmentBeforeStart,
            after = PluginHookEvent.EnvironmentStarted,
        ),
        Target(
            "environment.stop",
            RegionContracts.EnvironmentStop.id,
            { JSONObject().put("environment", env) },
            modifies = null,
            breach = null,
            before = PluginHookEvent.EnvironmentBeforeStop,
            after = null,
        ),
        Target(
            "session.open",
            RegionContracts.SessionOpen.id,
            {
                JSONObject().put("environment", env).put("command", JSONArray(listOf("/bin/bash", "-l")))
                    .put("workingDirectory", JSONObject.NULL).put("variables", JSONObject().put("HOME", "/root"))
                    .put("title", JSONObject.NULL)
            },
            { it.put("title", "work") },
            { it.getJSONObject("environment").put("name", "other") },
            before = null,
            after = PluginHookEvent.SessionOpened,
            sessionId = 12,
            session = PluginSessionContext(null, 7),
        ),
    )

    private suspend fun Rig.call(target: Target, origin: RegionCallOrigin = RegionCallOrigin.Person) =
        run(target.region, target.args(), origin, sessionId = target.sessionId)

    /** Fires the hook the backend fires after the work and waits for it. */
    private suspend fun Rig.finish(target: Target) {
        val event = target.after ?: return
        chains.completed(target.region, debian, target.session)
        awaitEvent("hook legacy ${event.wireName}")
    }

    /** A link program that makes the target's change, or just lets the call through. */
    private fun Runner.watching(id: String, target: Target) {
        programs[id] = { params ->
            val args = params.getJSONObject("args")
            target.modifies?.invoke(args)
            proceed(args)
        }
    }

    // endregion

    // region Schema 2 and schema 3 side by side

    @Test
    fun `old hooks keep their count and their place whether or not a schema 3 link shares the region`() = runBlocking {
        for (target in targets) {
            val alone = Rig(legacy())
            alone.call(target)
            alone.finish(target)

            val shared = Rig(legacy(), plugin("watch", intercepts = listOf(program(target.region, *target.behaviors.toTypedArray()))))
            shared.runner.watching("watch", target)
            completed(shared.call(target))
            shared.finish(target)

            val expected = listOfNotNull(target.before?.let { "hook legacy ${it.wireName}" }, "impl", target.after?.let { "hook legacy ${it.wireName}" })
            assertEquals(target.label, expected, alone.legacySequence())
            assertEquals(target.label, expected, shared.legacySequence())
            // The new link is outside: it runs first, and the host's work comes after the old before-hook.
            assertEquals(target.label, "link watch", shared.events.first())
            // A schema 2 link appears in the trace only where it has a hook to run before the work.
            assertEquals(target.label, if (target.before != null) listOf("watch", "legacy") else listOf("watch"), shared.traces.first().links.map { it.plugin })
        }
    }

    @Test
    fun `stacked schema 3 changes settle before the old hook runs, which then sees the final call`() = runBlocking {
        val start = targets.single { it.label == "environment.start" }
        val s = Rig(
            legacy(),
            plugin("first", intercepts = listOf(program(start.region, ModifyArgs, order = RegionOrder.Early))),
            plugin("second", intercepts = listOf(program(start.region, ModifyArgs))),
        )
        s.runner.programs["first"] = { params ->
            val args = params.getJSONObject("args")
            args.getJSONObject("variables").put("A", "1")
            proceed(args)
        }
        s.runner.programs["second"] = { params ->
            val args = params.getJSONObject("args")
            assertEquals("1", args.getJSONObject("variables").getString("A"))
            args.getJSONObject("variables").put("B", "2")
            proceed(args)
        }
        val result = completed(s.call(start))
        assertEquals(listOf("link first", "link second", "hook legacy environment.beforeStart", "impl"), s.events)
        assertEquals("""{"A":"1","B":"2"}""", s.implemented.single().getJSONObject("variables").toString())
        assertEquals(listOf("first", "second"), result.changedBy)
        assertEquals(listOf("first", "second", "legacy"), s.trace.links.map { it.plugin })
    }

    @Test
    fun `a schema 3 cancel stops the call before any old hook is told of it`() = runBlocking {
        for (target in targets.filter { Cancel in RegionContracts.catalog.find(it.region)!!.behaviors }) {
            val s = Rig(
                legacy(),
                plugin("early", intercepts = listOf(program(target.region, ModifyArgs, order = RegionOrder.Early))),
                plugin("stopper", intercepts = listOf(program(target.region, Cancel))),
            )
            s.runner.programs["early"] = { params -> proceed(params.getJSONObject("args").also { target.modifies!!(it) }) }
            s.runner.programs["stopper"] = { cancelling("Not now") }
            val result = s.call(target) as RegionCallResult.Cancelled
            assertEquals(target.label, "stopper", result.by)
            assertEquals(target.label, listOf("link early", "link stopper"), s.events)
            assertTrue(target.label, s.implemented.isEmpty())
            assertEquals(target.label, HookFinalStatus.Cancelled, s.trace.final.status)
        }
    }

    @Test
    fun `a schema 3 replacer of its own runtime takes the call and the old hook is not told`() = runBlocking {
        val start = targets.single { it.label == "environment.start" }
        val s = Rig(legacy(), plugin("rt", intercepts = listOf(program(start.region, Replace))))
        s.runner.programs["rt"] = { RpcResult.Ok(JSONObject().put("outcome", "return").put("value", JSONObject().put("started", true))) }
        val result = completed(s.run(start.region, start.args(), environment = ownRuntime))
        assertEquals("rt", result.replacedBy)
        assertEquals(listOf("link rt"), s.events)
        assertEquals(HookFinalStatus.Replaced, s.trace.final.status)

        // In an environment the plugin's runtime does not run, the replacer is not in the chain at all.
        val other = completed(s.run(start.region, start.args()))
        assertEquals(null, other.replacedBy)
        assertEquals(listOf("link rt", "hook legacy environment.beforeStart", "impl"), s.events)
    }

    @Test
    fun `an old hook that keeps failing is still called on every call`() = runBlocking {
        val start = targets.single { it.label == "environment.start" }
        val s = Rig(legacy())
        s.failingHooks += "legacy"
        repeat(7) { completed(s.call(start)) }
        assertEquals(7, s.events.count { it == "hook legacy environment.beforeStart" })
        assertEquals(7, s.implemented.size)
        assertFalse(s.breaker.isSuspended("legacy", start.region))
    }

    @Test
    fun `a schema 3 link the breaker holds back does not take the old hook with it`() = runBlocking {
        val start = targets.single { it.label == "environment.start" }
        val s = Rig(legacy(), plugin("flaky", intercepts = listOf(program(start.region, ModifyArgs))))
        s.runner.programs["flaky"] = { RpcResult.Closed }
        repeat(4) { completed(s.call(start)) }
        assertEquals(3, s.events.count { it == "link flaky" })
        assertEquals(HookSkipReason.Suspended, s.link("flaky").skipReason)
        assertEquals(4, s.events.count { it == "hook legacy environment.beforeStart" })
        assertEquals(4, s.implemented.size)
    }

    @Test
    fun `flows the AI, MCP or a plugin started keep the old hooks and meet no schema 3 link in any region`() = runBlocking {
        for (target in targets) {
            val baseline = Rig(legacy())
            baseline.call(target)
            val s = Rig(legacy(), plugin("watch", intercepts = listOf(program(target.region, *target.behaviors.toTypedArray()))))
            s.runner.programs["watch"] = { error("no link may see this call") }
            for (origin in listOf(RegionCallOrigin.Ai, RegionCallOrigin.Mcp, RegionCallOrigin.Plugin)) {
                completed(s.call(target, origin))
            }
            assertEquals(target.label, baseline.legacySequence() * 3, s.legacySequence())
            assertTrue(target.label, s.events.none { it.startsWith("link") })
            assertTrue(target.label, s.traces.all { trace -> trace.links.none { it.plugin == "watch" } })
            assertEquals(target.label, listOf("ai", "mcp", "plugin"), s.traces.map { it.origin })
            assertTrue(target.label, s.breaker.suspensions.value.isEmpty())

            // The person's own actions, on this device or the remote page, and the app's, do pass.
            for (origin in listOf(RegionCallOrigin.Person, RegionCallOrigin.Remote, RegionCallOrigin.System)) {
                s.runner.programs["watch"] = { params -> proceed(params.getJSONObject("args")) }
                completed(s.call(target, origin))
            }
            assertEquals(target.label, 3, s.events.count { it == "link watch" })
        }
    }

    private operator fun <T> List<T>.times(count: Int): List<T> = (0 until count).flatMap { this }

    // endregion

    // region Conflicts the first tests left open

    @Test
    fun `three argument changes stack by tier and the person's order breaks ties`() = runBlocking {
        val ids = listOf("a", "b", "c")
        fun rig(choices: RegionChoices = RegionChoices(), early: String? = null) = Rig(
            *ids.map { id ->
                plugin(id, intercepts = listOf(program(probeId, ModifyArgs, order = if (id == early) RegionOrder.Early else RegionOrder.Normal)))
            }.toTypedArray(),
            choices = choices,
            installedAt = mapOf("a" to 1L, "b" to 2L, "c" to 3L),
        ).also { s ->
            for (id in ids) {
                s.runner.programs[id] = { params ->
                    val args = params.getJSONObject("args")
                    proceed(args.put("tags", args.getJSONArray("tags").put(id)))
                }
            }
        }

        val byTime = rig()
        completed(byTime.probe())
        assertEquals("""["0","a","b","c"]""", byTime.implemented.single().getJSONArray("tags").toString())

        val ordered = rig(RegionChoices().withOrder(probeId, listOf("c", "b", "a")))
        completed(ordered.probe())
        assertEquals("""["0","c","b","a"]""", ordered.implemented.single().getJSONArray("tags").toString())

        val tiered = rig(RegionChoices().withOrder(probeId, listOf("c", "b", "a")), early = "b")
        completed(tiered.probe())
        assertEquals("""["0","b","c","a"]""", tiered.implemented.single().getJSONArray("tags").toString())
    }

    @Test
    fun `three result changes stack from the host outward and the trace tells each its part`() = runBlocking {
        val s = Rig(
            plugin("a", intercepts = listOf(program(probeId, ModifyResult, order = RegionOrder.Early))),
            plugin("b", intercepts = listOf(program(probeId, ModifyResult))),
            plugin("c", intercepts = listOf(program(probeId, ModifyResult, order = RegionOrder.Late))),
        )
        for (id in listOf("a", "b", "c")) {
            s.runner.programs[id] = { params -> returning(next(id, params).result().getString("value") + "+$id") }
        }
        val result = completed(s.probe())
        assertEquals("host+c+b+a", result.result.getString("value"))
        assertEquals(listOf("a", "b", "c"), result.changedBy)
        assertEquals("\"host+c\"", s.link("b").changes.single().before.json)
    }

    @Test
    fun `a failed link in the middle hands the next one the arguments it was given`() = runBlocking {
        val s = Rig(
            plugin("good", intercepts = listOf(program(probeId, ModifyArgs, order = RegionOrder.Early))),
            plugin("bad", intercepts = listOf(program(probeId, ModifyArgs))),
            plugin("last", intercepts = listOf(program(probeId, ModifyArgs, order = RegionOrder.Late))),
        )
        s.runner.programs["good"] = { params -> proceed(params.getJSONObject("args").put("name", "good")) }
        s.runner.programs["bad"] = { params -> proceed(params.getJSONObject("args").put("name", "bad").put("fixed", "x")) }
        s.runner.programs["last"] = { params ->
            assertEquals("good", params.getJSONObject("args").getString("name"))
            proceed(params.getJSONObject("args").put("tags", JSONArray(listOf("0", "last"))))
        }
        completed(s.probe())
        assertEquals("good", s.implemented.single().getString("name"))
        assertEquals("f", s.implemented.single().getString("fixed"))
        assertEquals(HookFailureKind.InvalidOutput, s.link("bad").failure!!.kind)
        assertEquals(HookTraceOutcome.ModifyArgs, s.link("last").outcome)
    }

    @Test
    fun `a timed out link in the middle keeps the changes made outside it and does not stop the rest`() = runBlocking {
        val s = Rig(
            plugin("first", intercepts = listOf(program(probeId, ModifyArgs, order = RegionOrder.Early))),
            plugin("slow", intercepts = listOf(program(probeId, ModifyArgs))),
            plugin("last", intercepts = listOf(program(probeId, ModifyArgs, order = RegionOrder.Late))),
            budgets = RegionBudgets(programLinkMs = 100),
        )
        s.runner.programs["first"] = { params -> proceed(params.getJSONObject("args").put("name", "first")) }
        s.runner.programs["slow"] = { awaitCancellation() }
        s.runner.programs["last"] = { params -> proceed(params.getJSONObject("args").put("tags", JSONArray(listOf("0", "last")))) }
        completed(s.probe())
        assertEquals("first", s.implemented.single().getString("name"))
        assertEquals("""["0","last"]""", s.implemented.single().getJSONArray("tags").toString())
        assertEquals(HookTraceOutcome.Timeout, s.link("slow").outcome)
        assertEquals(listOf("slow"), s.runner.cancelled)
    }

    @Test
    fun `a middle cancel reaches the outer wrapper and the links inside it are never called`() = runBlocking {
        val s = Rig(
            plugin("outer", intercepts = listOf(program(probeId, ModifyResult, order = RegionOrder.Early))),
            plugin("middle", intercepts = listOf(program(probeId, Cancel))),
            plugin("inner", intercepts = listOf(program(probeId, ModifyArgs, order = RegionOrder.Late))),
        )
        s.runner.programs["outer"] = { params -> next("outer", params); returning("too late") }
        s.runner.programs["middle"] = { cancelling("no") }
        s.runner.programs["inner"] = { proceed() }
        val result = s.run(probeId, probeArgs()) as RegionCallResult.Cancelled
        assertEquals("middle", result.by)
        assertEquals(listOf("link outer", "link middle"), s.events)
        assertEquals("middle", s.trace.final.by)
    }

    @Test
    fun `a script link cancels in its before phase, outside a program that would cancel too`() = runBlocking {
        val s = Rig(
            plugin("script", intercepts = listOf(script(probeId, Cancel, ModifyResult, phases = listOf(InterceptPhase.Before, InterceptPhase.After)))),
            plugin("program", intercepts = listOf(program(probeId, Cancel))),
            installedAt = mapOf("script" to 1L, "program" to 2L),
        )
        s.runner.scripts["script"] = { _, _ -> cancelling("script says no") }
        s.runner.programs["program"] = { cancelling("program says no") }
        val result = s.run(probeId, probeArgs()) as RegionCallResult.Cancelled
        assertEquals("script", result.by)
        assertEquals("script says no", result.reason)
        assertEquals(listOf("link script intercept/before"), s.events)
    }

    @Test
    fun `one replacer needs no choice, three need one, and the one chosen leaves both others superseded`() = runBlocking {
        val replacers = arrayOf(
            plugin("one", intercepts = listOf(program(probeId, Replace))),
            plugin("two", intercepts = listOf(program(probeId, Replace))),
            plugin("three", intercepts = listOf(program(probeId, Replace))),
        )
        fun Rig.answering() = also { s -> for (id in listOf("one", "two", "three")) s.runner.programs[id] = { returning(id) } }

        val lone = Rig(replacers[0]).answering()
        assertEquals("one", completed(lone.probe()).result.getString("value"))

        val undecided = Rig(*replacers).answering()
        assertEquals("host", completed(undecided.probe()).result.getString("value"))
        assertEquals(listOf("one", "two", "three").map { HookSkipReason.Undecided }, undecided.trace.links.map { it.skipReason })

        // Choosing two over only one still leaves two against three open: no one is picked for the person.
        val partial = Rig(*replacers, choices = RegionChoices().preferring(probeId, "two", listOf("one"))).answering()
        assertEquals("host", completed(partial.probe()).result.getString("value"))

        val chosen = Rig(*replacers, choices = RegionChoices().preferring(probeId, "two", listOf("one", "three"))).answering()
        val result = completed(chosen.probe())
        assertEquals("two", result.result.getString("value"))
        assertEquals("two", result.replacedBy)
        assertEquals(listOf("two"), chosen.events.map { it.removePrefix("link ") })
        assertEquals(HookSkipReason.Superseded, chosen.link("one").skipReason)
        assertEquals(HookSkipReason.Superseded, chosen.link("three").skipReason)
    }

    @Test
    fun `a replacer with a wrapper outside it and a canceller outside it or inside it`() = runBlocking {
        // A result changer outside the replacer sees what the replacer produced.
        val wrapped = Rig(
            plugin("outer", intercepts = listOf(program(probeId, ModifyResult, order = RegionOrder.Early))),
            plugin("replacer", intercepts = listOf(program(probeId, Replace))),
        )
        wrapped.runner.programs["outer"] = { params -> returning(next("outer", params).result().getString("value") + "+outer") }
        wrapped.runner.programs["replacer"] = { returning("replaced") }
        val result = completed(wrapped.probe())
        assertEquals("replaced+outer", result.result.getString("value"))
        assertEquals("replacer", result.replacedBy)
        assertEquals(listOf("outer"), result.changedBy)
        assertTrue(wrapped.implemented.isEmpty())

        // A canceller outside it keeps the replacer from running; one inside it is never reached.
        for (cancellerOrder in listOf(RegionOrder.Early, RegionOrder.Late)) {
            val s = Rig(
                plugin("replacer", intercepts = listOf(program(probeId, Replace))),
                plugin("canceller", intercepts = listOf(program(probeId, Cancel, order = cancellerOrder))),
            )
            s.runner.programs["replacer"] = { returning("replaced") }
            s.runner.programs["canceller"] = { cancelling("no") }
            val outcome = s.run(probeId, probeArgs())
            if (cancellerOrder == RegionOrder.Early) {
                assertTrue(outcome is RegionCallResult.Cancelled)
                assertEquals(listOf("link canceller"), s.events)
            } else {
                assertEquals("replaced", completed(outcome).result.getString("value"))
                assertEquals(HookSkipReason.InsideReplacer, s.link("canceller").skipReason)
                assertEquals(listOf("link replacer"), s.events)
            }
        }
    }

    @Test
    fun `a link the breaker holds back is skipped, the rest of the chain runs, and resuming brings it back`() = runBlocking {
        val s = Rig(
            plugin("flaky", intercepts = listOf(program(probeId, ModifyArgs, order = RegionOrder.Early))),
            plugin("steady", intercepts = listOf(program(probeId, ModifyArgs))),
        )
        s.runner.programs["flaky"] = { RpcResult.Error(RpcError(RpcCodes.PLUGIN_FAILED, "Nope")) }
        s.runner.programs["steady"] = { params -> proceed(params.getJSONObject("args").put("name", "steady")) }
        repeat(3) { completed(s.probe()) }
        assertTrue(s.breaker.isSuspended("flaky", probeId))
        assertEquals(3, s.events.count { it == "link flaky" })

        s.events.clear()
        s.implemented.clear()
        completed(s.probe())
        assertEquals(listOf("link steady", "impl"), s.events)
        assertEquals("steady", s.implemented.single().getString("name"))
        assertEquals(HookSkipReason.Suspended, s.link("flaky").skipReason)

        // It is held in this region only, and not counted again while it is held.
        assertFalse(s.breaker.isSuspended("flaky", RegionContracts.EnvironmentStart.id))
        assertTrue(s.breaker.resume("flaky", probeId))
        s.events.clear()
        completed(s.probe())
        assertEquals(listOf("link flaky", "link steady", "impl"), s.events)
    }

    @Test
    fun `a suspended replacer stays out and a suspended canceller no longer stops anything`() = runBlocking {
        val s = Rig(
            plugin("replacer", intercepts = listOf(program(probeId, Replace))),
            plugin("canceller", intercepts = listOf(program(probeId, Cancel, order = RegionOrder.Early))),
        )
        s.runner.programs["replacer"] = { returning("replaced") }
        s.runner.programs["canceller"] = { cancelling("no") }
        for (id in listOf("replacer", "canceller")) {
            repeat(3) { s.breaker.observe(id, probeId, HookTraceOutcome.Failed) }
        }
        val result = completed(s.probe())
        assertEquals("host", result.result.getString("value"))
        assertTrue(s.events == listOf("impl"))
        assertEquals(listOf(HookSkipReason.Suspended, HookSkipReason.Suspended), s.trace.links.map { it.skipReason })
    }

    // endregion

    // region One fault of every kind in every blocking region

    private fun faulty(target: Target, vararg may: RegionBehavior) = plugin("bad", intercepts = listOf(program(target.region, *may)))

    /** The call came out as if the faulty link were not there: the host ran once, with the original arguments. */
    private fun Rig.assertLetThrough(target: Target) {
        assertEquals(target.label, 1, implemented.size)
        assertEquals(target.label, target.args().toString(), implemented.single().toString())
        assertEquals(target.label, HookFinalStatus.Completed, trace.final.status)
        assertEquals(target.label, listOf("bad"), trace.links.map { it.plugin })
        assertEquals(target.label, listOf("link bad", "impl"), events)
    }

    @Test
    fun `a program that runs out of time is cancelled and the call goes on in every blocking region`() = runBlocking {
        for (target in targets) {
            val s = Rig(faulty(target, *target.behaviors.toTypedArray()), budgets = RegionBudgets(programLinkMs = 100))
            s.runner.programs["bad"] = { awaitCancellation() }
            completed(s.call(target))
            s.assertLetThrough(target)
            assertEquals(target.label, HookTraceOutcome.Timeout, s.link("bad").outcome)
            assertEquals(target.label, listOf("bad"), s.runner.cancelled)
        }
    }

    @Test
    fun `a program that crashes or answers with an error is let through in every blocking region`() = runBlocking {
        for (target in targets) {
            for ((answer, kind) in listOf(
                RpcResult.Closed to HookFailureKind.Crash,
                RpcResult.Error(RpcError(RpcCodes.PLUGIN_FAILED, "Nope")) to HookFailureKind.Error,
            )) {
                val s = Rig(faulty(target, *target.behaviors.toTypedArray()))
                s.runner.programs["bad"] = { answer }
                completed(s.call(target))
                s.assertLetThrough(target)
                assertEquals(target.label, HookTraceOutcome.Failed, s.link("bad").outcome)
                assertEquals(target.label, kind, s.link("bad").failure!!.kind)
            }
        }
    }

    @Test
    fun `output that is not an outcome, or is not valid JSON of one, is let through in every blocking region`() = runBlocking {
        val answers = listOf(
            RpcResult.Ok(JSONObject().put("outcome", "maybe")),
            RpcResult.Ok(JSONObject()),
            RpcResult.Ok("proceed"),
            RpcResult.Ok(JSONObject().put("outcome", "proceed").put("args", "not an object")),
        )
        for (target in targets) {
            for (answer in answers) {
                val s = Rig(faulty(target, *target.behaviors.toTypedArray()))
                s.runner.programs["bad"] = { answer }
                completed(s.call(target))
                s.assertLetThrough(target)
                assertEquals(target.label, HookFailureKind.InvalidOutput, s.link("bad").failure!!.kind)
            }
        }
    }

    @Test
    fun `a behavior the link never registered for is refused in every blocking region`() = runBlocking {
        for (target in targets) {
            val answers = listOf(
                cancelling("not registered"),
                returning("not registered"),
            )
            for (answer in answers) {
                val s = Rig(faulty(target, Observe))
                s.runner.programs["bad"] = { answer }
                completed(s.call(target))
                s.assertLetThrough(target)
                assertEquals(target.label, HookFailureKind.BeyondRegistration, s.link("bad").failure!!.kind)
            }
        }
    }

    @Test
    fun `a change that breaks the contract is refused in every region that lets links change arguments`() = runBlocking {
        for (target in targets.filter { it.breach != null }) {
            val s = Rig(faulty(target, ModifyArgs))
            s.runner.programs["bad"] = { params -> proceed(params.getJSONObject("args").also { target.breach!!(it) }) }
            completed(s.call(target))
            s.assertLetThrough(target)
            assertEquals(target.label, HookFailureKind.InvalidOutput, s.link("bad").failure!!.kind)
        }
    }

    @Test
    fun `a one-shot script that runs out of time or ends without answering is let through in every blocking region`() = runBlocking {
        for (target in targets) {
            for (answer in listOf<suspend () -> RpcResult>({ awaitCancellation() }, { RpcResult.Closed })) {
                val s = Rig(
                    plugin("bad", intercepts = listOf(script(target.region, Observe))),
                    budgets = RegionBudgets(scriptLinkMs = 100),
                )
                s.runner.scripts["bad"] = { _, _ -> answer() }
                completed(s.call(target))
                assertEquals(target.label, listOf("link bad intercept/before", "impl"), s.events)
                assertEquals(target.label, target.args().toString(), s.implemented.single().toString())
                val outcome = s.link("bad").outcome
                assertTrue(target.label, outcome == HookTraceOutcome.Timeout || outcome == HookTraceOutcome.Failed)
            }
        }
    }

    @Test
    fun `a chain that spends its budget leaves the later links out in every blocking region`() = runBlocking {
        for (target in targets) {
            val s = Rig(
                plugin("slow", intercepts = listOf(program(target.region, Observe, order = RegionOrder.Early))),
                plugin("late", intercepts = listOf(program(target.region, Observe))),
                budgets = RegionBudgets(programLinkMs = 1_000, chainMs = 100),
            )
            s.runner.programs["slow"] = { delay(150); proceed() }
            s.runner.programs["late"] = { proceed() }
            completed(s.call(target))
            assertEquals(target.label, HookTraceOutcome.Timeout, s.link("slow").outcome)
            assertEquals(target.label, HookSkipReason.ChainBudget, s.link("late").skipReason)
            assertEquals(target.label, listOf("link slow", "impl"), s.events)
        }
    }

    @Test
    fun `a faulty link is counted against its region only and the breaker trips on the third`() = runBlocking {
        for (target in targets) {
            val s = Rig(faulty(target, Observe))
            s.runner.programs["bad"] = { RpcResult.Closed }
            repeat(3) { completed(s.call(target)) }
            assertTrue(target.label, s.breaker.isSuspended("bad", target.region))
            assertEquals(target.label, 1, s.breaker.suspensions.value.size)
            completed(s.call(target))
            assertEquals(target.label, 3, s.events.count { it == "link bad" })
            assertEquals(target.label, 4, s.implemented.size)
            assertNotNull(s.trace.links.single().skipReason)
        }
    }

    // endregion
}
