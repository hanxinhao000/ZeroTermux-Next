package dev.zerotermux.plugins.data

import dev.zerotermux.common.GuardKind
import dev.zerotermux.common.RepairMode
import dev.zerotermux.common.withCrashGuard
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.profileFor
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.InterceptPhase
import dev.zerotermux.plugins.PluginSessionContext
import dev.zerotermux.plugins.SCRIPT_HOST_RUNTIMES
import dev.zerotermux.plugins.data.rpc.RpcCodes
import dev.zerotermux.plugins.data.rpc.RpcError
import dev.zerotermux.plugins.data.rpc.RpcReply
import dev.zerotermux.plugins.data.rpc.RpcResult
import dev.zerotermux.plugins.region.InterceptOutcome
import dev.zerotermux.plugins.region.RegionBehavior
import dev.zerotermux.plugins.region.RegionBudgets
import dev.zerotermux.plugins.region.RegionCallOrigin
import dev.zerotermux.plugins.region.RegionCatalog
import dev.zerotermux.plugins.region.RegionCategory
import dev.zerotermux.plugins.region.RegionChain
import dev.zerotermux.plugins.region.RegionContract
import dev.zerotermux.plugins.region.RegionContracts
import dev.zerotermux.plugins.region.RegionDeclareResult
import dev.zerotermux.plugins.region.RegionFieldChange
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.region.RegionInvariant
import dev.zerotermux.plugins.region.RegionLinkForm
import dev.zerotermux.plugins.region.RegionOrder
import dev.zerotermux.plugins.region.RegionProblem
import dev.zerotermux.plugins.region.RegionRegistration
import dev.zerotermux.plugins.region.RegionSource
import dev.zerotermux.plugins.region.Schema2HookMoment
import dev.zerotermux.plugins.region.argsProblems
import dev.zerotermux.plugins.region.behavior
import dev.zerotermux.plugins.region.cancelReason
import dev.zerotermux.plugins.region.changedFields
import dev.zerotermux.plugins.region.resultProblems
import dev.zerotermux.plugins.region.schema2Hook
import dev.zerotermux.plugins.region.schema2Path
import dev.zerotermux.plugins.region.skipReason
import dev.zerotermux.plugins.region.translateSchema2
import dev.zerotermux.plugins.PluginManifest
import dev.zerotermux.plugins.region.RegionDeclaration
import dev.zerotermux.plugins.runs.HookChangeTarget
import dev.zerotermux.plugins.runs.HookFailure
import dev.zerotermux.plugins.runs.HookFailureKind
import dev.zerotermux.plugins.runs.HookFieldChange
import dev.zerotermux.plugins.runs.HookFinalStatus
import dev.zerotermux.plugins.runs.HookForm
import dev.zerotermux.plugins.runs.HookOrder
import dev.zerotermux.plugins.runs.HookSkipReason
import dev.zerotermux.plugins.runs.HookSource
import dev.zerotermux.plugins.runs.HookTraceFinal
import dev.zerotermux.plugins.runs.HookTraceLink
import dev.zerotermux.plugins.runs.HookTraceOutcome
import dev.zerotermux.plugins.runs.HookValue
import dev.zerotermux.plugins.runs.PluginHookTrace
import dev.zerotermux.plugins.scriptsApplyTo
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/** A host rule on a plugin's changed arguments: (plugin id, before, after) to what is wrong, or null. */
internal typealias RegionArgRule = (String, JSONObject, JSONObject) -> String?

/**
 * Runs the environment and session flows through their region chains (protocol 3, section 5).
 *
 * A blocking call goes through [call]: schema 3 links outermost, each wrapping the rest of
 * the chain. A program link gets `hook/invoke` and may run the rest itself through
 * `hook/next` ([onHookNext]); a one-shot script link gets `intercept/before` and
 * `intercept/after` around the rest. Every link's output is checked against the region's
 * contract, and a link that breaks it, fails, crashes or runs out of time is let through
 * with its arguments unchanged. Translated schema 2 links sit innermost: their before-hooks
 * run once the chain lets the call through, just before the host's implementation, one
 * plugin after another in plugin id order, each waited for and counted against no budget;
 * their after-hooks run from [completed] once the work the call set off has completed, in
 * one asynchronous run in the same order. So old hooks see the call that really runs and
 * keep the count and timing they always had. Nothing runs in repair mode.
 *
 * [registry] follows [plugins] on every call: enabled plugins take part through their
 * translations and their static `intercepts` entries, and the others are withdrawn, so a
 * call sees the plugins as they are at that moment, as the hooks always did. Program links
 * come and go with the program instances that register them in the same [registry].
 */
internal class PluginRegionChains(
    private val plugins: StateFlow<List<InstalledPlugin>>,
    private val profiles: StateFlow<List<RuntimeProfile>>,
    private val hooks: PluginLifecycleHooks,
    private val scope: CoroutineScope,
    private val registry: PluginRegionRegistry = PluginRegionRegistry(),
    /** How schema 3 links are reached; null while nothing runs programs or one-shot scripts, which skips them as unavailable. */
    private val links: RegionLinkRunner? = null,
    /** Where each call's trace goes ([PluginHookTraces.record] in the app). */
    private val traces: (PluginHookTrace) -> Unit = {},
    /** Holds back a plugin that keeps failing in a region; shared with the detail page. */
    private val breaker: PluginRegionBreaker = PluginRegionBreaker(),
    private val budgets: RegionBudgets = RegionBudgets(),
    /** When a plugin was installed, which orders schema 3 links the person has not ordered. */
    private val installedAt: (InstalledPlugin) -> Long = { 0L },
    private val catalog: RegionCatalog = RegionContracts.catalog,
    private val repairMode: () -> Boolean = { RepairMode.requested },
    /**
     * Returns once the installed plugins have been scanned ([PluginStore.awaitLoaded]). Before
     * the first scan of a new process the list is empty because nothing was read yet, so a
     * chain resolved then would silently leave every plugin out.
     */
    private val awaitLoaded: suspend () -> Unit = {},
    /**
     * Host rules a plugin's changed arguments must also keep, beyond the contract's types and
     * access (for example that an added bind exposes the plugin's own directory only). A rule
     * gets the changing plugin's id and the arguments before and after, and returns what is
     * wrong or null; a link that breaks one fails like any invalid output and is let through.
     */
    private val argRules: Map<RegionId, RegionArgRule> = emptyMap(),
    /** Where each call's in-place mark goes: what the person sees beside the result (plan E7). */
    private val marks: PluginCallMarks = PluginCallMarks(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val newInvocation: () -> String = { "inv-" + UUID.randomUUID() },
) {
    private val lock = Any()

    /** The plugin list [registry] was last brought in line with. */
    private var loaded: List<InstalledPlugin>? = null

    /** The plugins [registry] holds declarations for. */
    private var declared: Set<String> = emptySet()

    /** Program links waiting on their `hook/invoke` answer, by invocation and program. */
    private val frames = ConcurrentHashMap<FrameKey, Frame>()

    /**
     * Brings the registry in line with the plugin list now and returns that list. Calls do it
     * themselves; the program host does it when a plugin changes, because a program registers
     * at its handshake, before any call has looked at the list.
     */
    fun refresh(): List<InstalledPlugin> = synchronized(lock) {
        val now = plugins.value
        if (now !== loaded) {
            load(now)
            loaded = now
        }
        now
    }

    /**
     * Runs one call of [call]'s region through its chain and [implementation], the host's own
     * work, which receives the arguments the links settled on and returns the contract's
     * result. Writes the call's trace whatever the outcome. A [RegionImplementationException]
     * no link answered for reaches the caller after the trace is written.
     */
    suspend fun call(
        call: RegionCall,
        implementation: suspend (JSONObject) -> JSONObject,
    ): RegionCallResult {
        val contract = checkNotNull(catalog.find(call.region)) { "no contract for ${call.region}" }
        check(contract.category == RegionCategory.Blocking) { "${call.region} is not a blocking region" }
        val invocation = newInvocation()
        if (repairMode()) return RegionCallResult.Completed(invocation, implementation(call.args), call.args)
        awaitLoaded()
        // Region-activated programs register at their handshake, so the call waits for them first.
        if (call.origin.interceptable) links?.activate(call.region, call.environment.id, budgets.programLinkMs)
        val (chain, byId) = resolve(call.region, call.environment, call.sessionId, call.origin)
        val result = CallRun(call, contract, chain, byId, invocation, implementation).execute()
        marks.record(call, markSubject(call, result), result)
        return result
    }

    /**
     * The environment a call's mark belongs to. A creation runs before its record has an id,
     * so a completed one is marked on the environment it made.
     */
    private fun markSubject(call: RegionCall, result: RegionCallResult): Long =
        if (call.region == RegionContracts.EnvironmentCreate.id && result is RegionCallResult.Completed) {
            result.result.getJSONObject("environment").getLong("id")
        } else {
            call.environment.id
        }

    /**
     * Tells [region]'s links that the work a call set off has completed: the environment
     * came up, the session's process started, the install finished. The links run on [scope]
     * and nothing waits for them.
     */
    fun completed(region: RegionId, environment: LinuxEnvironment, session: PluginSessionContext? = null) {
        if (repairMode()) return
        scope.launch {
            awaitLoaded()
            observe(region, Schema2HookMoment.After, environment, session)
        }
    }

    /**
     * Tells the schema 3 links of [call]'s notification region that something happened
     * (protocol 3, 5.6): programs get `region/notify`, one-shot scripts declaring `after` an
     * `intercept/after`. It runs on [scope], nothing waits for it and no answer changes
     * anything; the trace lists who was told. Calls the AI, an MCP client or a plugin started
     * tell no one, as with blocking calls (plan E3).
     */
    fun notify(call: RegionCall) {
        if (repairMode() || !call.origin.interceptable) return
        val contract = checkNotNull(catalog.find(call.region)) { "no contract for ${call.region}" }
        check(contract.category == RegionCategory.Notification) { "${call.region} is not a notification region" }
        scope.launch { tell(call) }
    }

    private suspend fun tell(call: RegionCall) {
        val (chain, byId) = resolve(call.region, call.environment, call.sessionId, call.origin)
        val told = chain.links.filterNot { it.innermost }
        if (told.isEmpty()) return
        val runner = links
        val invocation = newInvocation()
        val startedAt = clock()
        val begun = System.nanoTime()
        val params = JSONObject()
            .put("invocation", invocation)
            .put("region", call.region.toString())
            .put("phase", "after")
            .put("args", JSONObject(call.args.toString()))
            .put("result", JSONObject())
        val records = told.map { link ->
            val linkBegun = System.nanoTime()
            val form = link.form
            val (outcome, skip) = when {
                runner == null -> HookTraceOutcome.Skipped to HookSkipReason.Unavailable
                form is RegionLinkForm.Script -> when {
                    InterceptPhase.After !in form.phases -> null to null
                    !runner.runsScripts -> HookTraceOutcome.Skipped to HookSkipReason.Unavailable
                    else -> when (
                        withTimeoutOrNull(budgets.scriptLinkMs) {
                            runner.runScript(byId.getValue(link.pluginId), call.environment, form.script, "intercept/after", params)
                        }
                    ) {
                        null -> HookTraceOutcome.Timeout to null
                        is RpcResult.Ok -> HookTraceOutcome.Observe to null
                        else -> HookTraceOutcome.Failed to null
                    }
                }
                runner.notify(link.pluginId, call.environment.id, "region/notify", params) -> HookTraceOutcome.Observe to null
                else -> HookTraceOutcome.Skipped to HookSkipReason.NotReady
            }
            outcome ?: return@map null
            HookTraceLink(
                plugin = link.pluginId,
                source = HookSource.Schema3,
                form = if (form is RegionLinkForm.Script) HookForm.Script else HookForm.Program,
                order = link.declaration.order.toHookOrder(),
                outcome = outcome,
                ownMs = if (skip == null) (System.nanoTime() - linkBegun) / 1_000_000 else null,
                skipReason = skip,
                failure = if (outcome == HookTraceOutcome.Failed) HookFailure(HookFailureKind.Error, "the script failed") else null,
            )
        }.filterNotNull()
        if (records.isEmpty()) return
        traces(
            PluginHookTrace(
                invocation = invocation,
                region = call.region,
                environmentId = call.environment.id,
                sessionId = call.sessionId,
                origin = call.origin.wireName,
                startedAt = startedAt,
                durationMs = (System.nanoTime() - begun) / 1_000_000,
                links = records,
                final = HookTraceFinal(HookFinalStatus.Completed),
            ),
        )
    }

    /**
     * Serves a program's `hook/next` for the link [pluginId]'s program in [environmentId] is
     * running: hands the request to the call waiting on that link and answers with what the
     * rest of the chain produced. Whoever answers the program's requests forwards the method here.
     */
    suspend fun onHookNext(pluginId: String, environmentId: Long, params: JSONObject): RpcReply {
        val invocation = params.opt("invocation") as? String
            ?: return RpcReply.Err(RpcError(RpcCodes.INVALID_PARAMS, "invocation missing"))
        val frame = frames[FrameKey(invocation, pluginId, environmentId)]
            ?: return RpcReply.Err(RpcError(RpcCodes.INVALID_STATE, "no hook/invoke of this invocation is waiting"))
        if (!frame.claimNext()) return RpcReply.Err(RpcError(RpcCodes.INVALID_STATE, "hook/next was already called"))
        val raw = params.opt("args")
        val args = raw as? JSONObject
        val malformed = raw != null && raw != JSONObject.NULL && args == null
        val reply = CompletableDeferred<RpcReply>()
        if (frame.events.trySend(FrameEvent.Next(args, malformed, reply)).isFailure) {
            return RpcReply.Err(RpcError(RpcCodes.INVALID_STATE, "the call has ended"))
        }
        return reply.await()
    }

    private suspend fun observe(
        region: RegionId,
        moment: Schema2HookMoment,
        environment: LinuxEnvironment,
        session: PluginSessionContext?,
    ) {
        if (repairMode()) return
        if (schema2Hook(region, moment) == null) return
        val (chain, byId) = resolve(region, environment, sessionId = null, origin = null)
        val profile = profiles.value.profileFor(environment)
        for (link in chain.links) {
            val script = hookScript(link, region, moment, byId) ?: continue
            hooks.run(byId.getValue(link.pluginId), environment, profile, script.first, script.second, session)
        }
    }

    /** The translated hook [link] runs at [moment] of [region], with its script; null when it has none there. */
    private fun hookScript(
        link: RegionRegistration,
        region: RegionId,
        moment: Schema2HookMoment,
        byId: Map<String, InstalledPlugin>,
    ) = run {
        val event = schema2Hook(region, moment) ?: return@run null
        val source = link.declaration.source as? RegionSource.Schema2 ?: return@run null
        if (RegionBehavior.Observe !in link.behaviors || event.schema2Path !in source.contributions) return@run null
        val script = byId[link.pluginId]?.manifest?.contributions?.hooks?.get(event) ?: return@run null
        event to script
    }

    /**
     * The chain one call in [region] runs through, with the plugins as they are now. A null
     * [origin] asks for the translated links only. A link applies where its plugin and
     * scope reach the environment and session, where scripts can run, and, for a replacer
     * bound to its own runtime, only in that runtime's environments. Calls the AI, an MCP
     * client or a plugin started leave schema 3 links out entirely (plan E3).
     */
    private fun resolve(
        region: RegionId,
        environment: LinuxEnvironment,
        sessionId: Long?,
        origin: RegionCallOrigin?,
    ): Pair<RegionChain, Map<String, InstalledPlugin>> {
        val current = refresh()
        val byId = current.associateBy { it.id }
        val profile = profiles.value.profileFor(environment)
        val ownRuntimeOnly = catalog.find(region)?.invariants?.contains(RegionInvariant.ReplaceOwnRuntimeOnly) == true
        val chain = registry.chain(region) { link ->
            val plugin = byId[link.pluginId]
            plugin != null &&
                (link.innermost || origin?.interceptable == true) &&
                link.reaches(environment.id, sessionId) &&
                environment.runtime in SCRIPT_HOST_RUNTIMES &&
                plugin.appliesTo(environment) &&
                plugin.manifest.scriptsApplyTo(environment, profile) &&
                (!link.replaces || !ownRuntimeOnly || environment.pluginRuntime?.pluginId == link.pluginId)
        }
        return chain to byId
    }

    /**
     * Brings [registry] in line with [current]: enabled plugins declared and their static
     * links registered, the rest withdrawn.
     */
    private fun load(current: List<InstalledPlugin>) {
        val enabled = current.filter { it.enabled }
        val ids = enabled.mapTo(HashSet()) { it.id }
        (declared - ids).forEach(registry::withdraw)
        for (plugin in enabled) {
            val translated = translateSchema2(plugin.manifest).declarations
            val intercepts = plugin.manifest.intercepts
            val declarations = plugin.manifest.regionDeclarations()
            val result = registry.declare(plugin.id, installedAt(plugin), declarations)
            // The translation table only uses behaviors the contracts offer, which the
            // translation tests check for every key, and the schema 3 parser refuses
            // intercepts with the registry's own check; a refusal here is a fault in either.
            check(result == RegionDeclareResult.Accepted) { "the regions of ${plugin.id} were refused: $result" }
            for (declaration in translated) {
                // A runtime that replaces and a hook that watches are separate contributions:
                // two links, so only the runtime competes with other replacers.
                val (replacing, other) = declaration.may.partition { it == RegionBehavior.Replace }
                for (part in listOf(other, replacing)) {
                    if (part.isEmpty()) continue
                    registry.register(plugin.id, declaration.region, part.toSet(), form = RegionLinkForm.Translated)
                }
            }
            for (entry in intercepts) {
                val script = entry.script ?: continue
                registry.register(
                    plugin.id, entry.region, entry.may,
                    form = if (entry.engine == null) RegionLinkForm.Script(script, entry.phases.toSet()) else RegionLinkForm.Js(script),
                )
            }
        }
        declared = ids
    }

    /** What the rest of a chain produced, as a link sees it. */
    private sealed interface Step {
        data class Done(val result: JSONObject) : Step

        data class Cancelled(val by: String, val reason: String?) : Step

        data class Failed(val error: RegionImplementationException) : Step
    }

    /** What one schema 3 link settled on: its trace entry and what happens next. */
    private data class LinkEnd(
        val outcome: HookTraceOutcome,
        val then: Then,
        val failure: HookFailure? = null,
        val changes: List<HookFieldChange> = emptyList(),
    )

    private sealed interface Then {
        /** Run the rest of the chain with [args]. */
        data class RunRest(val args: JSONObject) : Then

        /** The link's answer stands; the rest is not run (again). */
        data class Finish(val step: Step) : Then
    }

    private data class FrameKey(val invocation: String, val pluginId: String, val environmentId: Long)

    private sealed interface FrameEvent {
        data class Answer(val result: RpcResult) : FrameEvent

        data class Next(
            val args: JSONObject?,
            val malformed: Boolean,
            val reply: CompletableDeferred<RpcReply>,
        ) : FrameEvent
    }

    /** One program link waiting on its answer, which `hook/next` requests reach through [events]. */
    private class Frame {
        val events = Channel<FrameEvent>(Channel.UNLIMITED)
        private var nextClaimed = false

        @Synchronized
        fun claimNext(): Boolean {
            if (nextClaimed) return false
            nextClaimed = true
            return true
        }

        /** Ends the frame: a `hook/next` still queued learns the call is over. */
        fun close() {
            events.close()
            while (true) {
                val event = events.tryReceive().getOrNull() ?: break
                if (event is FrameEvent.Next) {
                    event.reply.complete(RpcReply.Err(RpcError(RpcCodes.INVALID_STATE, "the call has ended")))
                }
            }
        }
    }

    /** A link's own time: wall time, paused while the host serves its `hook/next`. */
    private class Stopwatch {
        private var spent = 0L
        private var since: Long? = now()

        fun ms(): Long = spent + (since?.let { now() - it } ?: 0L)

        fun pause() {
            spent = ms()
            since = null
        }

        fun resume() {
            since = now()
        }

        private fun now() = System.nanoTime() / 1_000_000
    }

    /** One blocking call on its way through the chain, with what its trace will say. */
    private inner class CallRun(
        private val call: RegionCall,
        private val contract: RegionContract,
        private val chain: RegionChain,
        private val byId: Map<String, InstalledPlugin>,
        private val invocation: String,
        private val implementation: suspend (JSONObject) -> JSONObject,
    ) {
        private val links = chain.links
        private val records = arrayOfNulls<HookTraceLink>(chain.applied.size)
        private var chainSpent = 0L
        private var replacedBy: String? = null
        private var ranWith: JSONObject = call.args

        suspend fun execute(): RegionCallResult {
            val startedAt = clock()
            val begun = System.nanoTime()
            for (link in chain.applied) {
                if (links.any { it === link }) continue
                val by = chain.superseded.firstOrNull { it.pluginId == link.pluginId }?.by
                skip(link, if (by != null) HookSkipReason.Superseded else HookSkipReason.Undecided, by)
            }
            var final = HookTraceFinal(HookFinalStatus.Aborted)
            try {
                val step = runFrom(0, call.args)
                final = when (step) {
                    is Step.Done -> replacedBy?.let { HookTraceFinal(HookFinalStatus.Replaced, by = it) }
                        ?: HookTraceFinal(HookFinalStatus.Completed)
                    is Step.Cancelled -> HookTraceFinal(HookFinalStatus.Cancelled, by = step.by, reason = step.reason)
                    is Step.Failed -> HookTraceFinal(HookFinalStatus.Failed, failureKind = HookFailureKind.Error)
                }
                return when (step) {
                    is Step.Done -> RegionCallResult.Completed(
                        invocation, step.result, ranWith, replacedBy,
                        records.filterNotNull().filter {
                            it.outcome == HookTraceOutcome.ModifyArgs || it.outcome == HookTraceOutcome.ModifyResult
                        }.map { it.plugin }.distinct(),
                    )
                    is Step.Cancelled -> RegionCallResult.Cancelled(invocation, step.by, step.reason)
                    is Step.Failed -> throw step.error
                }
            } finally {
                traces(
                    PluginHookTrace(
                        invocation = invocation,
                        region = call.region,
                        environmentId = call.environment.id,
                        sessionId = call.sessionId,
                        origin = call.origin.wireName,
                        startedAt = startedAt,
                        durationMs = (System.nanoTime() - begun) / 1_000_000,
                        links = records.filterNotNull(),
                        final = final,
                    ),
                )
            }
        }

        private suspend fun runFrom(index: Int, args: JSONObject): Step {
            if (index == links.size) return implement(args)
            val link = links[index]
            if (link.innermost) return runTranslated(index, args)
            breaker.suspensionOf(link.pluginId, call.region)?.let { held ->
                skip(link, held.skipReason)
                return runFrom(index + 1, args)
            }
            if (chainSpent >= budgets.chainMs) {
                skip(link, HookSkipReason.ChainBudget)
                return runFrom(index + 1, args)
            }
            val runner = links()
            if (runner == null) {
                skip(link, HookSkipReason.Unavailable)
                return runFrom(index + 1, args)
            }
            return when (val form = link.form) {
                RegionLinkForm.Program -> runProgram(index, runner, args)
                is RegionLinkForm.Script -> if (runner.runsScripts) {
                    runScript(index, runner, form, args)
                } else {
                    skip(link, HookSkipReason.Unavailable)
                    runFrom(index + 1, args)
                }
                RegionLinkForm.Translated -> error("translated links sit innermost")
                is RegionLinkForm.Js -> error("JS links only join the session streams, which never chain calls")
            }
        }

        private fun links(): RegionLinkRunner? = this@PluginRegionChains.links

        /** Translated links: before-hooks in order, then the host's work, which a translated runtime carries out. */
        private suspend fun runTranslated(index: Int, args: JSONObject): Step {
            val profile = profiles.value.profileFor(call.environment)
            var runtime: RegionRegistration? = null
            for (link in links.subList(index, links.size)) {
                if (link.replaces) {
                    runtime = link
                    continue
                }
                val (event, script) = hookScript(link, call.region, Schema2HookMoment.Before, byId) ?: continue
                val begun = System.nanoTime()
                val end = hooks.run(byId.getValue(link.pluginId), call.environment, profile, event, script, call.session)
                val ownMs = (System.nanoTime() - begun) / 1_000_000
                record(
                    link,
                    when (end) {
                        HookRunEnd.Answered -> HookTraceOutcome.Observe
                        HookRunEnd.Failed -> HookTraceOutcome.Failed
                        HookRunEnd.TimedOut -> HookTraceOutcome.Timeout
                    },
                    ownMs = ownMs,
                    failure = if (end == HookRunEnd.Failed) HookFailure(HookFailureKind.Error, "the hook failed") else null,
                )
            }
            val step = implement(args)
            runtime?.let { link ->
                if (step is Step.Failed) {
                    record(link, HookTraceOutcome.Failed, failure = HookFailure(HookFailureKind.Error, step.error.message.orEmpty()))
                } else {
                    record(link, HookTraceOutcome.Replace)
                }
            }
            return step
        }

        private suspend fun implement(args: JSONObject): Step {
            ranWith = args
            return try {
                Step.Done(implementation(args))
            } catch (e: RegionImplementationException) {
                Step.Failed(e)
            }
        }

        private suspend fun runProgram(index: Int, runner: RegionLinkRunner, args: JSONObject): Step {
            val link = links[index]
            val environmentId = call.environment.id
            val budget = minOf(budgets.programLinkMs, budgets.chainMs - chainSpent)
            val watch = Stopwatch()
            val notReady = runner.prepare(link.pluginId, environmentId, call.region, budget)
            if (notReady != null) {
                chainSpent += watch.ms()
                skip(link, notReady)
                return runFrom(index + 1, args)
            }
            val key = FrameKey(invocation, link.pluginId, environmentId)
            val frame = Frame()
            frames[key] = frame
            var ownMs = 0L
            val end = try {
                coroutineScope {
                    val answer = launch {
                        val params = invokeParams(args, budget - watch.ms())
                        frame.events.trySend(FrameEvent.Answer(runner.invoke(link.pluginId, environmentId, params)))
                    }
                    drive(index, link, frame, answer, args, budget, watch).also {
                        ownMs = watch.ms()
                        answer.cancel()
                    }
                }
            } finally {
                frames.remove(key)
                frame.close()
            }
            chainSpent += ownMs
            return settle(index, link, end, ownMs)
        }

        /** Waits for [link]'s answer within its own time, serving its `hook/next` meanwhile. */
        private suspend fun drive(
            index: Int,
            link: RegionRegistration,
            frame: Frame,
            answer: Job,
            args: JSONObject,
            budget: Long,
            watch: Stopwatch,
        ): LinkEnd {
            var next: Step? = null
            var nextChanges = emptyList<HookFieldChange>()
            // Set once hook/next was refused: the link has failed, and its answer, still
            // awaited within its time so the program sees its refusal first, is ignored.
            var refused: LinkEnd? = null
            while (true) {
                val left = budget - watch.ms()
                val event = if (left <= 0) null else withTimeoutOrNull(left) { frame.events.receive() }
                when (event) {
                    null -> {
                        answer.cancel()
                        return refused
                            ?: LinkEnd(HookTraceOutcome.Timeout, next?.let(Then::Finish) ?: Then.RunRest(args), changes = nextChanges)
                    }
                    is FrameEvent.Next -> {
                        val refusal = withCrashGuard(link.pluginId, GuardKind.Interception) { nextRefusal(link, args, event) }
                        if (refusal != null) {
                            event.reply.complete(
                                RpcReply.Err(
                                    RpcError(
                                        RpcCodes.INVALID_PARAMS,
                                        "the arguments break the region's contract",
                                        JSONObject().put("problems", JSONArray(refusal.second.map { it.toJson() })),
                                    ),
                                ),
                            )
                            refused = LinkEnd(HookTraceOutcome.Failed, Then.RunRest(args), refusal.first)
                            continue
                        }
                        val used = event.args ?: args
                        nextChanges = changes(HookChangeTarget.Args, contract.args.let { fields -> changedFields(fields, args, used) })
                        watch.pause()
                        val step = runFrom(index + 1, used)
                        watch.resume()
                        next = step
                        event.reply.complete(replyFor(step))
                    }
                    is FrameEvent.Answer -> return refused ?: withCrashGuard(link.pluginId, GuardKind.Interception) {
                        answered(link, event.result, args, next, nextChanges)
                    }
                }
            }
        }

        /** Why [event]'s arguments are refused, or null when the rest may run with them. */
        private fun nextRefusal(
            link: RegionRegistration,
            args: JSONObject,
            event: FrameEvent.Next,
        ): Pair<HookFailure, List<RegionProblem>>? {
            if (event.malformed) {
                return HookFailure(HookFailureKind.InvalidOutput, "hook/next args is not an object") to
                    listOf(RegionProblem("args", "wrong-type"))
            }
            val given = event.args ?: return null
            if (RegionBehavior.ModifyArgs !in link.behaviors) {
                return HookFailure(HookFailureKind.BeyondRegistration, RegionBehavior.ModifyArgs.wireName) to
                    listOf(RegionProblem("args", "beyond-registration"))
            }
            val problems = contract.argsProblems(args, given)
            if (problems.isEmpty()) return null
            return HookFailure(HookFailureKind.InvalidOutput, summary(problems)) to problems
        }

        private fun replyFor(step: Step): RpcReply = when (step) {
            is Step.Done -> RpcReply.Ok(JSONObject().put("result", step.result))
            is Step.Cancelled -> RpcReply.Err(
                RpcError(
                    RpcCodes.CHAIN_CANCELLED,
                    "a link inside cancelled the call",
                    JSONObject().put("plugin", step.by).put("reason", step.reason ?: JSONObject.NULL),
                ),
            )
            is Step.Failed -> RpcReply.Err(
                RpcError(
                    RpcCodes.CHAIN_FAILED,
                    "the host's implementation failed",
                    JSONObject().put("message", step.error.message.orEmpty()),
                ),
            )
        }

        /** What a program's answer to `hook/invoke` comes to. */
        private fun answered(
            link: RegionRegistration,
            result: RpcResult,
            args: JSONObject,
            next: Step?,
            nextChanges: List<HookFieldChange>,
        ): LinkEnd = when (result) {
            is RpcResult.Ok -> judge(link, parseOutcome(result.result), args, next, nextChanges)
            is RpcResult.Error -> failed(next, args, HookFailureKind.Error, "error ${result.error.code}", nextChanges)
            RpcResult.Closed -> failed(next, args, HookFailureKind.Crash, "the program ended before answering", nextChanges)
            RpcResult.TimedOut -> LinkEnd(HookTraceOutcome.Timeout, next?.let(Then::Finish) ?: Then.RunRest(args), changes = nextChanges)
        }

        private suspend fun runScript(
            index: Int,
            runner: RegionLinkRunner,
            form: RegionLinkForm.Script,
            args: JSONObject,
        ): Step {
            val link = links[index]
            val plugin = byId.getValue(link.pluginId)
            val budget = minOf(budgets.scriptLinkMs, budgets.chainMs - chainSpent)
            var ownMs = 0L
            var before: LinkEnd? = null
            var argsIn = args
            if (InterceptPhase.Before in form.phases) {
                val begun = System.nanoTime()
                val answer = withTimeoutOrNull(budget) {
                    runner.runScript(plugin, call.environment, form.script, "intercept/before", invokeParams(args, budget))
                }
                ownMs += (System.nanoTime() - begun) / 1_000_000
                val end = if (answer == null) {
                    LinkEnd(HookTraceOutcome.Timeout, Then.RunRest(args))
                } else {
                    withCrashGuard(link.pluginId, GuardKind.Interception) { answered(link, answer, args, null, emptyList()) }
                }
                val rest = end.then
                if (rest !is Then.RunRest || end.outcome == HookTraceOutcome.Failed || end.outcome == HookTraceOutcome.Timeout) {
                    // A refused, failed or late before-phase ends the link; its after-phase is not run.
                    chainSpent += ownMs
                    return settle(index, link, end, ownMs)
                }
                before = end
                argsIn = rest.args
            }
            chainSpent += ownMs
            val step = runFrom(index + 1, argsIn)
            val beforeEnd = before ?: LinkEnd(HookTraceOutcome.Observe, Then.RunRest(argsIn))
            if (InterceptPhase.After !in form.phases || step is Step.Cancelled) {
                record(link, beforeEnd.outcome, ownMs, changes = beforeEnd.changes)
                return step
            }
            val left = budget - ownMs
            val begun = System.nanoTime()
            val answer = if (left <= 0) {
                null
            } else {
                withTimeoutOrNull(left) {
                    runner.runScript(plugin, call.environment, form.script, "intercept/after", afterParams(argsIn, step, left))
                }
            }
            val afterMs = (System.nanoTime() - begun) / 1_000_000
            ownMs += afterMs
            chainSpent += afterMs
            val after = if (answer == null) {
                LinkEnd(HookTraceOutcome.Timeout, Then.Finish(step))
            } else {
                withCrashGuard(link.pluginId, GuardKind.Interception) { answered(link, answer, argsIn, step, emptyList()) }
            }
            val outcome = when (after.outcome) {
                HookTraceOutcome.Observe -> beforeEnd.outcome
                else -> after.outcome
            }
            record(link, outcome, ownMs, after.failure, beforeEnd.changes + after.changes)
            return (after.then as Then.Finish).step
        }

        /**
         * Judges one outcome against the link's registration and the contract. [next] is what
         * the rest produced when the link ran it first ([nextChanges] the arguments it changed
         * on the way), null when it has not run.
         */
        private fun judge(
            link: RegionRegistration,
            outcome: InterceptOutcome<JSONObject, JSONObject>?,
            args: JSONObject,
            next: Step?,
            nextChanges: List<HookFieldChange>,
        ): LinkEnd {
            outcome ?: return failed(next, args, HookFailureKind.InvalidOutput, "no known outcome", nextChanges)
            val behavior = outcome.behavior(ranRest = next != null)
            // Answering without changing anything is within every registration.
            if (behavior != RegionBehavior.Observe && behavior !in link.behaviors) {
                return failed(next, args, HookFailureKind.BeyondRegistration, behavior.wireName, nextChanges)
            }
            return when (outcome) {
                is InterceptOutcome.Proceed -> when {
                    next != null && outcome.args != null ->
                        failed(next, args, HookFailureKind.InvalidOutput, "args after hook/next", nextChanges)
                    next != null -> LinkEnd(
                        if (nextChanges.isEmpty()) HookTraceOutcome.Observe else HookTraceOutcome.ModifyArgs,
                        Then.Finish(next),
                        changes = nextChanges,
                    )
                    outcome.args == null -> LinkEnd(HookTraceOutcome.Observe, Then.RunRest(args))
                    else -> {
                        val problems = contract.argsProblems(args, outcome.args)
                        val broken = if (problems.isEmpty()) argRules[call.region]?.invoke(link.pluginId, args, outcome.args) else null
                        if (problems.isNotEmpty() || broken != null) {
                            failed(null, args, HookFailureKind.InvalidOutput, broken ?: summary(problems), emptyList())
                        } else {
                            LinkEnd(
                                HookTraceOutcome.ModifyArgs,
                                Then.RunRest(outcome.args),
                                changes = changes(HookChangeTarget.Args, changedFields(contract.args, args, outcome.args)),
                            )
                        }
                    }
                }
                is InterceptOutcome.Return -> when (next) {
                    // The inner cancellation stands; a later answer only closes the link.
                    is Step.Cancelled -> LinkEnd(HookTraceOutcome.Observe, Then.Finish(next), changes = nextChanges)
                    else -> {
                        val original = (next as? Step.Done)?.result
                        val problems = contract.resultProblems(original, outcome.value)
                        when {
                            problems.isNotEmpty() ->
                                failed(next, args, HookFailureKind.InvalidOutput, summary(problems), nextChanges)
                            next == null -> LinkEnd(HookTraceOutcome.Replace, Then.Finish(Step.Done(outcome.value)))
                            else -> LinkEnd(
                                HookTraceOutcome.ModifyResult,
                                Then.Finish(Step.Done(outcome.value)),
                                changes = nextChanges + changes(
                                    HookChangeTarget.Result,
                                    changedFields(contract.result, original ?: JSONObject(), outcome.value),
                                ),
                            )
                        }
                    }
                }
                is InterceptOutcome.Cancel -> if (next != null) {
                    failed(next, args, HookFailureKind.InvalidOutput, "cancel after hook/next", nextChanges)
                } else {
                    LinkEnd(HookTraceOutcome.Cancel, Then.Finish(Step.Cancelled(link.pluginId, cancelReason(outcome.reason))))
                }
            }
        }

        /** A failed link is let through: the rest's own result when it ran, otherwise the rest with the arguments it received. */
        private fun failed(
            next: Step?,
            args: JSONObject,
            kind: HookFailureKind,
            detail: String,
            nextChanges: List<HookFieldChange>,
        ) = LinkEnd(
            HookTraceOutcome.Failed,
            next?.let(Then::Finish) ?: Then.RunRest(args),
            HookFailure(kind, detail),
            nextChanges,
        )

        /** Records [end] for the link at [index] and carries out what it settled on. */
        private suspend fun settle(index: Int, link: RegionRegistration, end: LinkEnd, ownMs: Long): Step {
            record(link, end.outcome, ownMs, end.failure, end.changes)
            return when (val then = end.then) {
                is Then.RunRest -> runFrom(index + 1, then.args)
                is Then.Finish -> {
                    if (end.outcome == HookTraceOutcome.Replace) {
                        replacedBy = link.pluginId
                        links.subList(index + 1, links.size).forEach { skip(it, HookSkipReason.InsideReplacer) }
                    }
                    then.step
                }
            }
        }

        private fun invokeParams(args: JSONObject, deadlineMs: Long): JSONObject = JSONObject()
            .put("invocation", invocation)
            .put("region", call.region.toString())
            .put("args", JSONObject(args.toString()))
            .put(
                "context",
                JSONObject().put("origin", call.origin.wireName).put("sessionId", call.sessionId ?: JSONObject.NULL),
            )
            .put("deadlineMs", deadlineMs.coerceAtLeast(0))

        private fun afterParams(args: JSONObject, step: Step, deadlineMs: Long): JSONObject =
            invokeParams(args, deadlineMs).put("phase", "after").apply {
                when (step) {
                    is Step.Done -> put("result", JSONObject(step.result.toString()))
                    is Step.Failed -> put("error", JSONObject().put("message", step.error.message.orEmpty()))
                    is Step.Cancelled -> Unit
                }
            }

        private fun skip(link: RegionRegistration, reason: HookSkipReason, by: String? = null) {
            record(link, HookTraceOutcome.Skipped, skipReason = reason, by = by)
        }

        private fun record(
            link: RegionRegistration,
            outcome: HookTraceOutcome,
            ownMs: Long? = null,
            failure: HookFailure? = null,
            changes: List<HookFieldChange> = emptyList(),
            skipReason: HookSkipReason? = null,
            by: String? = null,
        ) {
            // Schema 2 hooks run on every call whatever happens to them, as they always did.
            if (!link.innermost) breaker.observe(link.pluginId, call.region, outcome)
            val position = chain.applied.indexOfFirst { it === link }
            if (position < 0) return
            val translated = link.innermost
            records[position] = HookTraceLink(
                plugin = link.pluginId,
                source = if (link.declaration.source is RegionSource.Schema2) HookSource.Schema2 else HookSource.Schema3,
                form = when {
                    link.form is RegionLinkForm.Script -> HookForm.Script
                    !translated -> HookForm.Program
                    // A translated replacer is a runtime, carried out by its scripts.
                    link.replaces -> HookForm.Script
                    else -> HookForm.Hook
                },
                order = if (translated) null else link.declaration.order.toHookOrder(),
                outcome = outcome,
                ownMs = ownMs,
                skipReason = skipReason,
                by = by,
                failure = failure,
                changes = changes,
            )
        }
    }

    private fun changes(target: HookChangeTarget, fields: List<RegionFieldChange>): List<HookFieldChange> =
        fields.map { HookFieldChange(target, it.field, HookValue.bounded(it.before), HookValue.bounded(it.after)) }

    private fun summary(problems: List<RegionProblem>): String =
        problems.take(3).joinToString("; ") { "${it.path}: ${it.problem}" }
}

/** The outcome a link answered with, or null when it is not one this protocol knows. */
internal fun parseOutcome(answer: Any?): InterceptOutcome<JSONObject, JSONObject>? {
    val body = answer as? JSONObject ?: return null
    return when (body.opt("outcome")) {
        "proceed" -> {
            val args = body.opt("args")
            when {
                args == null || args == JSONObject.NULL -> InterceptOutcome.Proceed(null)
                args is JSONObject -> InterceptOutcome.Proceed(args)
                else -> null
            }
        }
        "return" -> (body.opt("value") as? JSONObject)?.let { InterceptOutcome.Return(it) }
        "cancel" -> InterceptOutcome.Cancel(body.opt("reason") as? String ?: "")
        else -> null
    }
}

private fun RegionOrder.toHookOrder(): HookOrder = when (this) {
    RegionOrder.Early -> HookOrder.Early
    RegionOrder.Normal -> HookOrder.Normal
    RegionOrder.Late -> HookOrder.Late
}

/**
 * Everything [this] manifest may do in regions: its schema 2 contributions translated, joined
 * with its own `intercepts`. One definition for the call chains and for the order and
 * replacer pages, so a page never lists a plugin the chain would not run.
 */
internal fun PluginManifest.regionDeclarations(): List<RegionDeclaration> {
    val translated = translateSchema2(this).declarations
    return if (intercepts.isEmpty()) {
        translated
    } else {
        mergeRegionDeclarations(translated, intercepts.map { it.toRegionDeclaration() })
    }
}
