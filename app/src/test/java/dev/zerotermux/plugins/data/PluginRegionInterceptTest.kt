package dev.zerotermux.plugins.data

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.OsReleaseInfo
import dev.zerotermux.environment.PluginRuntimeRef
import dev.zerotermux.environment.RuntimeKind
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
import dev.zerotermux.plugins.RuntimeContribution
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
import dev.zerotermux.plugins.region.RegionLinkForm
import dev.zerotermux.plugins.region.RegionOrder
import dev.zerotermux.plugins.region.RegionPreference
import dev.zerotermux.plugins.region.RegionRegisterResult
import dev.zerotermux.plugins.region.RegionSensitivity
import dev.zerotermux.plugins.region.RegionType
import dev.zerotermux.plugins.runs.HookFailureKind
import dev.zerotermux.plugins.runs.HookFinalStatus
import dev.zerotermux.plugins.runs.HookForm
import dev.zerotermux.plugins.runs.HookOrder
import dev.zerotermux.plugins.runs.HookSkipReason
import dev.zerotermux.plugins.runs.HookTraceLink
import dev.zerotermux.plugins.runs.HookTraceOutcome
import dev.zerotermux.plugins.runs.PluginHookTrace
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The wrapping primitive and its conflicts (protocol 3, section 5): one case for each way
 * links combine, and one for each way a link can fail. Links are driven through a fake
 * [RegionLinkRunner]; a program's `hook/next` goes back through [PluginRegionChains.onHookNext]
 * as the real request handler forwards it.
 */
class PluginRegionInterceptTest {

    /** A blocking region offering every behavior, with each field access once. */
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
    private val region = probe.id
    private val catalog = RegionCatalog(RegionContracts.catalog.contracts + probe)

    private val debian = LinuxEnvironment(
        id = 7,
        distribution = Distribution.Debian,
        runtime = RuntimeKind.PRoot,
        status = EnvironmentStatus.Stopped,
        osRelease = OsReleaseInfo(id = "debian"),
    )

    private fun args(name: String = "n", tags: List<String> = listOf("a"), fixed: String = "f") =
        JSONObject().put("name", name).put("tags", JSONArray(tags)).put("fixed", fixed)

    private fun text(en: String) = LocalizedText(mapOf("en" to en))

    private fun plugin(
        id: String,
        schema: Int = 3,
        intercepts: List<InterceptDeclaration> = emptyList(),
        hooks: Set<PluginHookEvent> = emptySet(),
        runtime: Boolean = false,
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
            contributions = PluginContributions(
                hooks = hooks.associateWith { "hooks/${it.wireName}.sh" },
                runtimes = if (runtime) {
                    listOf(RuntimeContribution("rt", text("Runtime"), "rt/c.sh", "rt/s.sh", "rt/x.sh", "rt/q.sh"))
                } else {
                    emptyList()
                },
            ),
            schema = schema,
            intercepts = intercepts,
        ),
        previousVersion = null,
        enabled = true,
        environments = null,
    )

    /** A program-handled entry (no script): its program registers the link. */
    private fun program(vararg may: RegionBehavior, order: RegionOrder = RegionOrder.Normal, on: RegionId = region) =
        InterceptDeclaration(on, may.toSet(), order, experimental = false)

    private fun script(vararg may: RegionBehavior, phases: List<InterceptPhase>, on: RegionId = region) =
        InterceptDeclaration(on, may.toSet(), RegionOrder.Normal, experimental = false, script = "intercept.sh", phases = phases)

    private class Runner : RegionLinkRunner {
        lateinit var chains: PluginRegionChains
        val programs = mutableMapOf<String, suspend Runner.(JSONObject) -> RpcResult>()
        val scripts = mutableMapOf<String, suspend Runner.(String, JSONObject) -> RpcResult>()
        val notReady = mutableMapOf<String, HookSkipReason>()
        val log = CopyOnWriteArrayList<String>()
        val cancelled = CopyOnWriteArrayList<String>()

        override suspend fun prepare(pluginId: String, environmentId: Long, region: RegionId, budgetMs: Long) =
            notReady[pluginId]

        override suspend fun invoke(pluginId: String, environmentId: Long, params: JSONObject): RpcResult {
            log += "$pluginId invoke"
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
            log += "${plugin.id} $method"
            return scripts.getValue(plugin.id).invoke(this, method, params)
        }

        /** What a program does to run the rest: `hook/next` through the executor. */
        suspend fun next(pluginId: String, params: JSONObject, args: JSONObject? = null): RpcReply =
            chains.onHookNext(
                pluginId, 7,
                JSONObject().put("invocation", params.getString("invocation")).apply { args?.let { put("args", it) } },
            )
    }

    private inner class Setup(
        vararg plugins: InstalledPlugin,
        budgets: RegionBudgets = RegionBudgets(),
        choices: RegionChoices = RegionChoices(),
        installedAt: Map<String, Long> = emptyMap(),
    ) {
        val runner = Runner()
        val traces = CopyOnWriteArrayList<PluginHookTrace>()
        val hookLog = CopyOnWriteArrayList<String>()
        val registry = PluginRegionRegistry(catalog, MemoryRegionChoiceStore(choices))
        val chains = PluginRegionChains(
            plugins = kotlinx.coroutines.flow.MutableStateFlow(plugins.toList()),
            profiles = kotlinx.coroutines.flow.MutableStateFlow(emptyList()),
            hooks = PluginLifecycleHooks(
                HookScript { plugin, _, _, event, _, _, _ ->
                    hookLog += "${plugin.id} ${event.wireName}"
                    PluginCallResult.Responded(PluginResponse(ok = true))
                },
            ),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            registry = registry,
            links = runner,
            traces = { traces += it },
            budgets = budgets,
            installedAt = { installedAt[it.id] ?: 0L },
            catalog = catalog,
            repairMode = { false },
        )

        init {
            runner.chains = chains
            // Declare as the executor will, then register each program link as its instance would.
            for (plugin in plugins) {
                val declarations = plugin.manifest.intercepts.map { it.toRegionDeclaration() }
                registry.declare(plugin.id, installedAt[plugin.id] ?: 0L, declarations)
                for (entry in plugin.manifest.intercepts.filter { it.script == null }) {
                    val result = registry.register(plugin.id, entry.region, entry.may, environmentId = 7)
                    assertTrue(result is RegionRegisterResult.Registered)
                }
            }
        }

        val implemented = CopyOnWriteArrayList<JSONObject>()

        suspend fun run(
            callArgs: JSONObject = args(),
            origin: RegionCallOrigin = RegionCallOrigin.Person,
            on: RegionId = region,
            environment: LinuxEnvironment = debian,
            implementation: suspend (JSONObject) -> JSONObject = { implemented += it; JSONObject().put("value", "host") },
        ): RegionCallResult = chains.call(RegionCall(on, environment, origin, callArgs), implementation)

        val trace: PluginHookTrace get() = traces.single()

        fun link(plugin: String): HookTraceLink = trace.links.single { it.plugin == plugin }
    }

    private fun proceed(args: JSONObject? = null) =
        RpcResult.Ok(JSONObject().put("outcome", "proceed").apply { args?.let { put("args", it) } })

    private fun returning(value: String) =
        RpcResult.Ok(JSONObject().put("outcome", "return").put("value", JSONObject().put("value", value)))

    private fun cancelling(reason: String) = RpcResult.Ok(JSONObject().put("outcome", "cancel").put("reason", reason))

    private fun RpcReply.result(): JSONObject = ((this as RpcReply.Ok).result as JSONObject).getJSONObject("result")

    private fun completed(result: RegionCallResult) = result as RegionCallResult.Completed

    // region Conflicts

    @Test
    fun `argument changes stack outermost first and each link sees the one before`() = runBlocking {
        val s = Setup(
            plugin("outer", intercepts = listOf(program(ModifyArgs, order = RegionOrder.Early))),
            plugin("inner", intercepts = listOf(program(ModifyArgs, order = RegionOrder.Late))),
        )
        s.runner.programs["outer"] = { params ->
            val a = params.getJSONObject("args")
            proceed(a.put("name", "outer").put("tags", a.getJSONArray("tags").put("outer")))
        }
        s.runner.programs["inner"] = { params ->
            val a = params.getJSONObject("args")
            assertEquals("outer", a.getString("name"))
            proceed(a.put("tags", a.getJSONArray("tags").put("inner")))
        }
        val result = completed(s.run())
        assertEquals("outer", s.implemented.single().getString("name"))
        assertEquals("""["a","outer","inner"]""", s.implemented.single().getJSONArray("tags").toString())
        assertEquals(listOf("outer", "inner"), result.changedBy)
        assertEquals(HookTraceOutcome.ModifyArgs, s.link("outer").outcome)
        assertEquals(listOf("name", "tags"), s.link("outer").changes.map { it.field })
        assertEquals("""["a","outer"]""", s.link("inner").changes.single().before.json)
        assertEquals(HookOrder.Early, s.link("outer").order)
        assertEquals(HookFinalStatus.Completed, s.trace.final.status)
    }

    @Test
    fun `result changes stack from the inside out`() = runBlocking {
        val s = Setup(
            plugin("outer", intercepts = listOf(program(ModifyResult, order = RegionOrder.Early))),
            plugin("inner", intercepts = listOf(program(ModifyResult, order = RegionOrder.Late))),
        )
        s.runner.programs["outer"] = { params ->
            val got = next("outer", params).result().getString("value")
            returning("$got+outer")
        }
        s.runner.programs["inner"] = { params ->
            val got = next("inner", params).result().getString("value")
            returning("$got+inner")
        }
        val result = completed(s.run())
        assertEquals("host+inner+outer", result.result.getString("value"))
        assertEquals(HookTraceOutcome.ModifyResult, s.link("inner").outcome)
        assertEquals("\"host+inner\"", s.link("outer").changes.single().before.json)
    }

    @Test
    fun `the outermost cancel wins and inner links are never called`() = runBlocking {
        val s = Setup(
            plugin("outer", intercepts = listOf(program(Cancel, order = RegionOrder.Early))),
            plugin("inner", intercepts = listOf(program(Cancel))),
        )
        s.runner.programs["outer"] = { cancelling("  Not now  ") }
        s.runner.programs["inner"] = { cancelling("me too") }
        val result = s.run() as RegionCallResult.Cancelled
        assertEquals("outer", result.by)
        assertEquals("Not now", result.reason)
        assertEquals(listOf("outer invoke"), s.runner.log)
        assertTrue(s.implemented.isEmpty())
        assertEquals(HookFinalStatus.Cancelled, s.trace.final.status)
        assertEquals("outer", s.trace.final.by)
    }

    @Test
    fun `competing replacers stay out until the person chooses one`() = runBlocking {
        val replacers = arrayOf(
            plugin("one", intercepts = listOf(program(Replace))),
            plugin("two", intercepts = listOf(program(Replace))),
        )
        val s = Setup(*replacers)
        s.runner.programs["one"] = { returning("one") }
        s.runner.programs["two"] = { returning("two") }
        assertEquals("host", completed(s.run()).result.getString("value"))
        assertTrue(s.runner.log.isEmpty())
        assertEquals(HookSkipReason.Undecided, s.link("one").skipReason)
        assertEquals(HookSkipReason.Undecided, s.link("two").skipReason)

        val chosen = Setup(*replacers, choices = RegionChoices().preferring(region, "two", listOf("one")))
        chosen.runner.programs.putAll(s.runner.programs)
        val result = completed(chosen.run())
        assertEquals("two", result.result.getString("value"))
        assertEquals("two", result.replacedBy)
        assertTrue(chosen.implemented.isEmpty())
        assertEquals(HookSkipReason.Superseded, chosen.link("one").skipReason)
        assertEquals("two", chosen.link("one").by)
        assertEquals(HookFinalStatus.Replaced, chosen.trace.final.status)
    }

    @Test
    fun `wrappers outside a replacer run and those inside are skipped`() = runBlocking {
        val s = Setup(
            plugin("outside", intercepts = listOf(program(ModifyArgs, order = RegionOrder.Early))),
            plugin("replacer", intercepts = listOf(program(Replace))),
            plugin("inside", intercepts = listOf(program(Observe, order = RegionOrder.Late))),
        )
        s.runner.programs["outside"] = { params -> proceed(params.getJSONObject("args").put("name", "x")) }
        s.runner.programs["replacer"] = { params ->
            assertEquals("x", params.getJSONObject("args").getString("name"))
            returning("replaced")
        }
        s.runner.programs["inside"] = { fail("inside a replacer"); proceed() }
        assertEquals("replaced", completed(s.run()).result.getString("value"))
        assertEquals(HookSkipReason.InsideReplacer, s.link("inside").skipReason)
        assertEquals(listOf("outside", "replacer", "inside"), s.trace.links.map { it.plugin })
    }

    @Test
    fun `an inner cancel reaches the outer link and its later answer cannot undo it`() = runBlocking {
        val s = Setup(
            plugin("outer", intercepts = listOf(program(ModifyResult, order = RegionOrder.Early))),
            plugin("inner", intercepts = listOf(program(Cancel))),
        )
        val seen = CompletableDeferred<RpcReply>()
        s.runner.programs["outer"] = { params ->
            seen.complete(next("outer", params))
            returning("override")
        }
        s.runner.programs["inner"] = { cancelling("blocked") }
        val result = s.run() as RegionCallResult.Cancelled
        assertEquals("inner", result.by)
        val error = (seen.await() as RpcReply.Err).error
        assertEquals(RpcCodes.CHAIN_CANCELLED, error.code)
        assertEquals("inner", error.data!!.getString("plugin"))
        assertEquals("blocked", error.data!!.getString("reason"))
    }

    @Test
    fun `a failed host implementation reaches the outer link, which may answer for it`() = runBlocking {
        val s = Setup(plugin("outer", intercepts = listOf(program(ModifyResult))))
        val seen = CompletableDeferred<RpcReply>()
        s.runner.programs["outer"] = { params ->
            seen.complete(next("outer", params))
            returning("rescued")
        }
        val result = completed(s.run { throw RegionImplementationException("disk full") })
        assertEquals("rescued", result.result.getString("value"))
        assertEquals(RpcCodes.CHAIN_FAILED, (seen.await() as RpcReply.Err).error.code)

        val unanswered = Setup(plugin("outer", intercepts = listOf(program(Observe))))
        unanswered.runner.programs["outer"] = { params -> unanswered.runner.next("outer", params); proceed() }
        try {
            unanswered.run { throw RegionImplementationException("disk full") }
            fail("the failure should reach the caller")
        } catch (e: RegionImplementationException) {
            assertEquals("disk full", e.message)
        }
        assertEquals(HookFinalStatus.Failed, unanswered.trace.final.status)
    }

    @Test
    fun `a replacer that answers wrongly is let through to the links inside and the host`() = runBlocking {
        val s = Setup(
            plugin("replacer", intercepts = listOf(program(Replace))),
            plugin("inside", intercepts = listOf(program(Observe, order = RegionOrder.Late))),
        )
        s.runner.programs["replacer"] = {
            RpcResult.Ok(JSONObject().put("outcome", "return").put("value", JSONObject().put("value", 3)))
        }
        s.runner.programs["inside"] = { proceed() }
        val result = completed(s.run())
        assertEquals("host", result.result.getString("value"))
        assertNull(result.replacedBy)
        assertEquals(HookFailureKind.InvalidOutput, s.link("replacer").failure!!.kind)
        assertEquals(HookTraceOutcome.Observe, s.link("inside").outcome)
    }

    @Test
    fun `tiers, then the person's order, then install time order the links`() = runBlocking {
        val s = Setup(
            plugin("late", intercepts = listOf(program(Observe, order = RegionOrder.Late))),
            plugin("old", intercepts = listOf(program(Observe))),
            plugin("new", intercepts = listOf(program(Observe))),
            plugin("picked", intercepts = listOf(program(Observe))),
            plugin("early", intercepts = listOf(program(Observe, order = RegionOrder.Early))),
            installedAt = mapOf("old" to 1L, "new" to 2L, "picked" to 3L),
            choices = RegionChoices().withOrder(region, listOf("picked")),
        )
        for (id in listOf("late", "old", "new", "picked", "early")) s.runner.programs[id] = { proceed() }
        s.run()
        assertEquals(
            listOf("early invoke", "picked invoke", "old invoke", "new invoke", "late invoke"),
            s.runner.log,
        )
    }

    @Test
    fun `a runtime's replacing link does not take its hook along or compete outside its environments`() = runBlocking {
        val start = RegionContracts.EnvironmentStart.id
        val own = debian.copy(runtime = RuntimeKind.Plugin, pluginRuntime = PluginRuntimeRef("a", "rt"))
        val s = Setup(
            plugin("a", schema = 2, hooks = setOf(PluginHookEvent.EnvironmentBeforeStart), runtime = true),
            plugin("b", schema = 2, hooks = setOf(PluginHookEvent.EnvironmentBeforeStart), runtime = true),
        )
        s.run(JSONObject(), on = start, environment = own) { JSONObject().put("started", true) }
        assertEquals(listOf("a environment.beforeStart", "b environment.beforeStart"), s.hookLog)
        assertEquals(
            listOf("a" to HookTraceOutcome.Observe, "b" to HookTraceOutcome.Observe, "a" to HookTraceOutcome.Replace),
            s.trace.links.map { it.plugin to it.outcome },
        )
        assertEquals(HookForm.Script, s.trace.links.last().form)
        assertTrue(s.trace.links.none { it.skipReason == HookSkipReason.Undecided })
    }

    // endregion

    // region Faults

    @Test
    fun `a link out of time is cancelled and let through with its arguments`() = runBlocking {
        val s = Setup(
            plugin("slow", intercepts = listOf(program(ModifyArgs))),
            budgets = RegionBudgets(programLinkMs = 150),
        )
        s.runner.programs["slow"] = { awaitCancellation() }
        completed(s.run())
        assertEquals("n", s.implemented.single().getString("name"))
        assertEquals(listOf("slow"), s.runner.cancelled)
        assertEquals(HookTraceOutcome.Timeout, s.link("slow").outcome)
    }

    @Test
    fun `time spent inside hook next does not count against the link`() = runBlocking {
        val s = Setup(
            plugin("wrapper", intercepts = listOf(program(Observe))),
            budgets = RegionBudgets(programLinkMs = 150),
        )
        s.runner.programs["wrapper"] = { params -> next("wrapper", params); proceed() }
        completed(s.run { delay(400); JSONObject().put("value", "slow host") })
        assertEquals(HookTraceOutcome.Observe, s.link("wrapper").outcome)
        assertTrue(s.link("wrapper").ownMs!! < 150)
    }

    @Test
    fun `links past the chain budget are skipped`() = runBlocking {
        val s = Setup(
            plugin("first", intercepts = listOf(program(Observe, order = RegionOrder.Early))),
            plugin("second", intercepts = listOf(program(Observe))),
            budgets = RegionBudgets(programLinkMs = 1_000, chainMs = 100),
        )
        s.runner.programs["first"] = { delay(150); proceed() }
        s.runner.programs["second"] = { proceed() }
        completed(s.run())
        assertEquals(HookTraceOutcome.Timeout, s.link("first").outcome)
        assertEquals(HookSkipReason.ChainBudget, s.link("second").skipReason)
        assertEquals(1, s.implemented.size)
    }

    @Test
    fun `a crashed, failing or not ready program is let through`() = runBlocking {
        val s = Setup(
            plugin("crash", intercepts = listOf(program(ModifyArgs, order = RegionOrder.Early))),
            plugin("error", intercepts = listOf(program(ModifyArgs))),
            plugin("cold", intercepts = listOf(program(ModifyArgs, order = RegionOrder.Late))),
        )
        s.runner.programs["crash"] = { RpcResult.Closed }
        s.runner.programs["error"] = { RpcResult.Error(RpcError(RpcCodes.PLUGIN_FAILED, "Nope")) }
        s.runner.notReady["cold"] = HookSkipReason.NotReady
        completed(s.run())
        assertEquals(1, s.implemented.size)
        assertEquals(HookFailureKind.Crash, s.link("crash").failure!!.kind)
        assertEquals(HookFailureKind.Error, s.link("error").failure!!.kind)
        assertEquals(HookSkipReason.NotReady, s.link("cold").skipReason)
    }

    @Test
    fun `output that breaks the contract or the registration fails the link only`() = runBlocking {
        val s = Setup(
            plugin("unknown", intercepts = listOf(program(ModifyArgs, order = RegionOrder.Early))),
            plugin("readonly", intercepts = listOf(program(ModifyArgs))),
            plugin("shrinks", intercepts = listOf(program(ModifyArgs))),
            plugin("beyond", intercepts = listOf(program(ModifyArgs, order = RegionOrder.Late))),
        )
        s.runner.programs["unknown"] = { RpcResult.Ok(JSONObject().put("outcome", "maybe")) }
        s.runner.programs["readonly"] = { params -> proceed(params.getJSONObject("args").put("fixed", "changed")) }
        s.runner.programs["shrinks"] = { params -> proceed(params.getJSONObject("args").put("tags", JSONArray())) }
        s.runner.programs["beyond"] = { cancelling("not registered") }
        completed(s.run())
        assertEquals(args().toString(), s.implemented.single().toString())
        assertEquals(HookFailureKind.InvalidOutput, s.link("unknown").failure!!.kind)
        assertTrue(s.link("readonly").failure!!.detail.contains("read-only"))
        assertTrue(s.link("shrinks").failure!!.detail.contains("append-only"))
        assertEquals(HookFailureKind.BeyondRegistration, s.link("beyond").failure!!.kind)
    }

    @Test
    fun `hook next with bad arguments is refused and the call goes on unchanged, once only`() = runBlocking {
        val s = Setup(plugin("bad", intercepts = listOf(program(ModifyArgs))))
        val replies = CopyOnWriteArrayList<RpcReply>()
        s.runner.programs["bad"] = { params ->
            replies += next("bad", params, params.getJSONObject("args").put("fixed", "x"))
            replies += next("bad", params)
            proceed()
        }
        completed(s.run())
        assertEquals("f", s.implemented.single().getString("fixed"))
        val refused = (replies[0] as RpcReply.Err).error
        assertEquals(RpcCodes.INVALID_PARAMS, refused.code)
        assertEquals("args.fixed", refused.data!!.getJSONArray("problems").getJSONObject(0).getString("path"))
        assertEquals(RpcCodes.INVALID_STATE, (replies[1] as RpcReply.Err).error.code)
        assertEquals(HookTraceOutcome.Failed, s.link("bad").outcome)
    }

    @Test
    fun `a cancel reason that breaks the rules is dropped but the cancel stands`() = runBlocking {
        val s = Setup(plugin("stop", intercepts = listOf(program(Cancel))))
        s.runner.programs["stop"] = { cancelling("bad\u0007reason") }
        val result = s.run() as RegionCallResult.Cancelled
        assertNull(result.reason)
    }

    @Test
    fun `an abandoned call is traced as aborted`() = runBlocking {
        val s = Setup(plugin("hang", intercepts = listOf(program(Observe))))
        s.runner.programs["hang"] = { params -> next("hang", params); proceed() }
        val started = CompletableDeferred<Unit>()
        val call = async(Dispatchers.Default) {
            s.run { started.complete(Unit); awaitCancellation() }
        }
        started.await()
        call.cancel()
        call.join()
        assertEquals(HookFinalStatus.Aborted, s.trace.final.status)
    }

    // endregion

    // region One-shot scripts

    @Test
    fun `a script changes the arguments before and the result after`() = runBlocking {
        val s = Setup(plugin("two", intercepts = listOf(script(ModifyArgs, ModifyResult, phases = listOf(InterceptPhase.Before, InterceptPhase.After)))))
        s.runner.scripts["two"] = { method, params ->
            if (method == "intercept/before") {
                proceed(params.getJSONObject("args").put("name", "before"))
            } else {
                assertEquals("after", params.getString("phase"))
                assertEquals("before", params.getJSONObject("args").getString("name"))
                returning(params.getJSONObject("result").getString("value") + "+after")
            }
        }
        val result = completed(s.run())
        assertEquals("before", s.implemented.single().getString("name"))
        assertEquals("host+after", result.result.getString("value"))
        assertEquals(HookTraceOutcome.ModifyResult, s.link("two").outcome)
        assertEquals(listOf("name", "value"), s.link("two").changes.map { it.field })
        assertEquals(HookForm.Script, s.link("two").form)
    }

    @Test
    fun `a script that runs out of time before skips its after phase`() = runBlocking {
        val s = Setup(
            plugin("slow", intercepts = listOf(script(Observe, phases = listOf(InterceptPhase.Before, InterceptPhase.After)))),
            budgets = RegionBudgets(scriptLinkMs = 100),
        )
        s.runner.scripts["slow"] = { _, _ -> awaitCancellation() }
        completed(s.run())
        assertEquals(listOf("slow intercept/before"), s.runner.log)
        assertEquals(HookTraceOutcome.Timeout, s.link("slow").outcome)
    }

    @Test
    fun `a script's after phase is told of a host failure and may answer for it`() = runBlocking {
        val s = Setup(plugin("after", intercepts = listOf(script(ModifyResult, phases = listOf(InterceptPhase.After)))))
        s.runner.scripts["after"] = { _, params ->
            assertEquals("broken", params.getJSONObject("error").getString("message"))
            returning("fallback")
        }
        assertEquals("fallback", completed(s.run { throw RegionImplementationException("broken") }).result.getString("value"))
    }

    @Test
    fun `a script cannot cancel after the fact`() = runBlocking {
        val s = Setup(plugin("late", intercepts = listOf(script(Observe, Cancel, phases = listOf(InterceptPhase.Before, InterceptPhase.After)))))
        s.runner.scripts["late"] = { method, _ -> if (method == "intercept/before") proceed() else cancelling("too late") }
        assertEquals("host", completed(s.run()).result.getString("value"))
        assertEquals(HookFailureKind.InvalidOutput, s.link("late").failure!!.kind)
    }

    // endregion

    // region Origins

    @Test
    fun `flows the AI, MCP or a plugin started pass no schema 3 link but keep the old hooks`() = runBlocking {
        val start = RegionContracts.EnvironmentStart.id
        val s = Setup(
            plugin("watcher", intercepts = listOf(program(Cancel, on = start))),
            plugin("legacy", schema = 2, hooks = setOf(PluginHookEvent.EnvironmentBeforeStart)),
        )
        s.runner.programs["watcher"] = { cancelling("no") }
        for (origin in listOf(RegionCallOrigin.Ai, RegionCallOrigin.Mcp, RegionCallOrigin.Plugin)) {
            completed(s.run(JSONObject(), origin = origin, on = start) { JSONObject().put("started", true) })
        }
        assertTrue(s.runner.log.isEmpty())
        assertEquals(3, s.hookLog.size)
        assertTrue(s.traces.all { trace -> trace.links.map { it.plugin } == listOf("legacy") })
        assertEquals(listOf("ai", "mcp", "plugin"), s.traces.map { it.origin })

        assertTrue(s.run(JSONObject(), origin = RegionCallOrigin.Remote, on = start) { JSONObject() } is RegionCallResult.Cancelled)
    }

    // endregion

    // region Saved choices

    @Test
    fun `choices survive in the file and a broken file loads as none`() {
        val dir = Files.createTempDirectory("choices").toFile()
        val file = File(dir, FileRegionChoiceStore.FILE_NAME)
        val first = PluginRegionRegistry(catalog, FileRegionChoiceStore(file))
        first.setOrder(region, listOf("b", "a"))
        first.chooseReplacer(region, "b", listOf("a"))

        val again = PluginRegionRegistry(catalog, FileRegionChoiceStore(file)).choices()
        assertEquals(listOf("b", "a"), again.order[region])
        assertEquals(setOf(RegionPreference("b", "a")), again.preferences[region])
        assertFalse(File(dir, "${file.name}.tmp").exists())

        file.writeText("{not json")
        val logged = CopyOnWriteArrayList<String>()
        assertEquals(RegionChoices(), FileRegionChoiceStore(file) { message, _ -> logged += message }.load())
        assertEquals(1, logged.size)
        dir.deleteRecursively()
    }

    // endregion

    @Test
    fun `static script links come from the manifest and programs register beside them`() = runBlocking {
        val s = Setup(plugin("both", intercepts = listOf(script(Observe, phases = listOf(InterceptPhase.After)))))
        s.runner.scripts["both"] = { _, _ -> proceed() }
        s.run()
        val link = s.registry.registrations(region).single()
        assertTrue(link.form is RegionLinkForm.Script)
        assertEquals(null, link.environmentId)
    }
}
