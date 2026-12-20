package dev.zerotermux.plugins.data

import dev.zerotermux.common.RepairMode
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.data.js.JsAnswer
import dev.zerotermux.plugins.data.js.JsCall
import dev.zerotermux.plugins.data.js.JsLinkRunner
import dev.zerotermux.plugins.data.js.JsScript
import dev.zerotermux.plugins.data.rpc.RpcCodes
import dev.zerotermux.plugins.data.rpc.RpcError
import dev.zerotermux.plugins.data.rpc.RpcResult
import dev.zerotermux.plugins.region.InterceptOutcome
import dev.zerotermux.plugins.region.RegionBehavior
import dev.zerotermux.plugins.region.RegionCallOrigin
import dev.zerotermux.plugins.region.RegionCatalog
import dev.zerotermux.plugins.region.RegionContract
import dev.zerotermux.plugins.region.RegionContracts
import dev.zerotermux.plugins.region.RegionLinkForm
import dev.zerotermux.plugins.region.RegionRegistration
import dev.zerotermux.plugins.region.RegionSuspension
import dev.zerotermux.plugins.region.SessionPause
import dev.zerotermux.plugins.region.SessionStreamDirection
import dev.zerotermux.plugins.region.StreamBudgets
import dev.zerotermux.plugins.region.StreamCounts
import dev.zerotermux.plugins.region.StreamLatency
import dev.zerotermux.plugins.region.StreamRewrite
import dev.zerotermux.plugins.region.argsProblems
import dev.zerotermux.plugins.runs.HookTraceOutcome
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * The synchronous links of local sessions' byte streams (protocol 3, 6.9; plan E2, E3, E5):
 * `session.input@1` rewrites or drops what the person sends, `session.output@1` rewrites
 * what the person's screen shows. Running programs take part through `hook/invoke` without
 * `hook/next`, and `intercepts` entries with `engine: "js"` through the app's JS engine with
 * the same call and outcome ([js]); either way one chunk at a time in chain order. A link
 * that is late, fails or answers outside its registration lets the chunk through as it
 * received it.
 *
 * Which chunks come here is the terminal's business: input the AI, an MCP client or a
 * plugin's session sends never does (`AgentInputUntouched`), and output rewriting only feeds
 * the person's screen (`RealOutputForAgents`). Streams are not traced chunk by chunk; each
 * session keeps counts per plugin ([counts]) and each direction its round trips ([latency]).
 *
 * [linked] answers in one volatile read while no plugin joined the region, and otherwise
 * from a chain cached until the registry or the plugin list changes, because the terminal
 * asks it for every keystroke and output chunk.
 */
internal class PluginSessionStreams(
    private val registry: PluginRegionRegistry,
    private val links: () -> RegionLinkRunner?,
    private val plugins: () -> List<InstalledPlugin>,
    val budgets: StreamBudgets = StreamBudgets(),
    private val repairMode: () -> Boolean = { RepairMode.requested },
    private val catalog: RegionCatalog = RegionContracts.catalog,
    /**
     * The breaker every link counts against (protocol 3, 5.10): a stream link that fails or
     * runs late three times in a row, or five times in ten minutes, drops out of its region.
     */
    private val breaker: PluginRegionBreaker = PluginRegionBreaker(),
    /** One line per chunk that met a link, for the E6 measurement; debug builds log it. */
    private val log: ((String) -> Unit)? = null,
    /** Runs the links of `engine: "js"` entries; null where no engine exists. */
    private val js: JsLinkRunner? = null,
    /** The environment a session runs in, which decides whether a JS link applies to it. */
    private val environmentOf: (Long) -> LinuxEnvironment? = { null },
    /** A JS script's `zt.log` lines and failures, by plugin id, for its author. */
    private val scriptLog: (String, String) -> Unit = { _, _ -> },
) {
    private data class ChainKey(val direction: SessionStreamDirection, val environmentId: Long, val sessionId: Long)

    private class CachedChain(val revision: Long, val plugins: List<InstalledPlugin>, val links: List<RegionRegistration>)

    private val chains = ConcurrentHashMap<ChainKey, CachedChain>()

    /** Sessions whose links were bypassed because a queue overflowed, with the registry revision then. */
    private val behind = ConcurrentHashMap<ChainKey, Long>()

    private val counts = ConcurrentHashMap<Long, ConcurrentHashMap<String, StreamCounts>>()

    private val latencies = SessionStreamDirection.entries.associateWith { LatencyRecorder() }

    private val pausedHere = MutableStateFlow<Set<SessionPause>>(emptySet())

    /**
     * The (plugin, session) pairs the person paused from the terminal's plugin mark (plan E7).
     * Only that session is affected; the plugin's registrations stay as they are, and the
     * pause ends with the session or when the person resumes it.
     */
    val sessionPauses: StateFlow<Set<SessionPause>> get() = pausedHere

    /** Holds [pluginId] back in [sessionId]'s stream links and observation; false when it already was. */
    fun pauseInSession(pluginId: String, sessionId: Long): Boolean {
        val pause = SessionPause(pluginId, sessionId)
        var added = false
        pausedHere.update { before -> (before + pause).also { added = it.size != before.size } }
        return added
    }

    fun resumeInSession(pluginId: String, sessionId: Long): Boolean {
        val pause = SessionPause(pluginId, sessionId)
        var removed = false
        pausedHere.update { before -> (before - pause).also { removed = it.size != before.size } }
        return removed
    }

    /** The breaker's holds, which end observation of the held region as they do its rewriting. */
    val suspensions: StateFlow<List<RegionSuspension>> get() = breaker.suspensions

    fun isPausedInSession(pluginId: String, sessionId: Long): Boolean = SessionPause(pluginId, sessionId) in pausedHere.value

    /** Whether any link rewrites [direction] of [sessionId] in [environmentId] now. */
    fun linked(direction: SessionStreamDirection, environmentId: Long, sessionId: Long): Boolean {
        if (!registry.hasLinks(direction.region) || repairMode()) return false
        val key = ChainKey(direction, environmentId, sessionId)
        if (behind[key] == registry.revision.value) return false
        return active(key).isNotEmpty()
    }

    /**
     * The chunk's queue grew past its cap: [direction] of the session goes through unchanged
     * until the links change, so a slow program cannot hold up typing or the screen.
     */
    fun fellBehind(direction: SessionStreamDirection, environmentId: Long, sessionId: Long) {
        behind[ChainKey(direction, environmentId, sessionId)] = registry.revision.value
        log?.invoke("${direction.region} session=$sessionId fell behind; links bypassed")
    }

    /**
     * Runs one chunk of [direction] through the session's links. [session] is the contract's
     * session record, [seq] counts the direction's chunks from 0. Never fails: a faulty link
     * is passed over.
     */
    suspend fun rewrite(
        direction: SessionStreamDirection,
        environmentId: Long,
        session: JSONObject,
        origin: RegionCallOrigin,
        seq: Long,
        bytes: ByteArray,
    ): StreamRewrite {
        if (repairMode()) return StreamRewrite.Bytes(bytes)
        val sessionId = session.getLong("id")
        val chain = active(ChainKey(direction, environmentId, sessionId))
        if (chain.isEmpty()) return StreamRewrite.Bytes(bytes)
        val runner = links()
        val contract = checkNotNull(catalog.find(direction.region))
        val begun = System.nanoTime()
        var current = bytes
        val changedBy = mutableListOf<String>()
        var cancelledBy: String? = null
        for (link in chain) {
            val args = JSONObject().put("session", session).put("bytes", BASE64.encodeToString(current))
            val params = JSONObject()
                .put("invocation", "inv-${direction.name.lowercase()}-$sessionId-$seq")
                .put("region", direction.region.toString())
                .put("args", args)
                .put("context", JSONObject().put("origin", origin.wireName).put("sessionId", sessionId).put("seq", seq))
                .put("deadlineMs", budgets.linkMs)
            val linkBegun = System.nanoTime()
            val form = link.form
            val answer = if (form is RegionLinkForm.Js) {
                when (val call = invokeJs(link.pluginId, form, params, current)) {
                    null -> {
                        log?.invoke("${direction.region} session=$sessionId seq=$seq plugin=${link.pluginId} form=js skipped: not-ready")
                        continue
                    }
                    else -> call
                }
            } else {
                val programs = runner ?: continue
                withTimeoutOrNull(budgets.linkMs) { programs.invoke(link.pluginId, environmentId, params) }
            }
            val us = (System.nanoTime() - linkBegun) / 1_000
            val ms = us / 1_000
            val end = judge(direction, link, answer, args, contract)
            count(sessionId, link.pluginId, direction, end)
            breaker.observe(link.pluginId, direction.region, end.outcome, crashed = (end as? LinkEnd.Failed)?.crashed == true)
            val shape = if (form is RegionLinkForm.Js) " form=js" else ""
            log?.invoke("${direction.region} session=$sessionId seq=$seq plugin=${link.pluginId}$shape bytes=${current.size} ms=$ms us=$us ${end.word}")
            when (end) {
                is LinkEnd.Rewritten -> {
                    current = end.bytes
                    changedBy += link.pluginId
                }
                is LinkEnd.Cancelled -> {
                    cancelledBy = link.pluginId
                    break
                }
                else -> Unit
            }
        }
        latencies.getValue(direction).add((System.nanoTime() - begun) / 1_000_000)
        return cancelledBy?.let(StreamRewrite::Cancelled) ?: StreamRewrite.Bytes(current, changedBy)
    }

    /**
     * One JS link's answer for the chunk [bytes], in the shape a program's `hook/invoke`
     * answer has so both are judged alike; null when the engine or the script is not ready,
     * which skips the link without counting against it.
     */
    private suspend fun invokeJs(pluginId: String, form: RegionLinkForm.Js, params: JSONObject, bytes: ByteArray): RpcResult? {
        val engine = js ?: return RpcResult.Closed
        val plugin = plugins().firstOrNull { it.id == pluginId } ?: return RpcResult.Closed
        // The chunk travels as raw bytes; the script finds it as a Uint8Array in args.bytes.
        val args = params.getJSONObject("args")
        val call = JSONObject()
        for (name in params.keys()) call.put(name, params.get(name))
        call.put("args", JSONObject().put("session", args.get("session")))
        val answer = when (val outcome = engine.invoke(JsScript(pluginId, plugin.manifest.version, form.script), call, bytes, budgets.linkMs)) {
            JsCall.NotReady -> return null
            is JsCall.Answered -> outcome.answer
        }
        answer.logs.forEach { scriptLog(pluginId, it) }
        return when (answer) {
            is JsAnswer.Returned -> RpcResult.Ok(
                JSONObject().apply {
                    answer.outcome?.let { put("outcome", it) }
                    answer.reason?.let { put("reason", it) }
                    answer.bytes?.let { put("args", JSONObject().put("session", args.get("session")).put("bytes", BASE64.encodeToString(it))) }
                },
            )
            is JsAnswer.Failed -> {
                scriptLog(pluginId, "${form.script}: ${answer.message}")
                RpcResult.Error(RpcError(RpcCodes.PLUGIN_FAILED, answer.message))
            }
            is JsAnswer.TimedOut -> RpcResult.TimedOut
            JsAnswer.Crashed -> RpcResult.Closed
        }
    }

    /** The JS scripts enabled plugins link into either stream now, for the engine to keep loaded. */
    fun jsScripts(): Set<JsScript> {
        val enabled = plugins().filter { it.enabled }.associateBy { it.id }
        return SessionStreamDirection.entries.flatMap { registry.registrations(it.region) }.mapNotNullTo(HashSet()) { link ->
            val form = link.form as? RegionLinkForm.Js ?: return@mapNotNullTo null
            val plugin = enabled[link.pluginId] ?: return@mapNotNullTo null
            JsScript(plugin.id, plugin.manifest.version, form.script)
        }
    }

    /** What each plugin did to [sessionId]'s streams so far, by plugin id. */
    fun counts(sessionId: Long): Map<String, StreamCounts> = counts[sessionId].orEmpty().toMap()

    /** The session ended: its counts and bypasses go. */
    fun forget(sessionId: Long) {
        counts.remove(sessionId)
        pausedHere.update { before -> before.filterNotTo(HashSet()) { it.sessionId == sessionId } }
        behind.keys.removeAll { it.sessionId == sessionId }
        chains.keys.removeAll { it.sessionId == sessionId }
    }

    /** The round trips of [direction]'s chains so far. */
    fun latency(direction: SessionStreamDirection): StreamLatency = latencies.getValue(direction).snapshot()

    /**
     * The plugins observing [sessionId]'s output (protocol 3, 6.8): programs registered with
     * `observe` whose registration reaches the session.
     */
    fun observers(environmentId: Long, sessionId: Long): Set<String> {
        if (repairMode()) return emptySet()
        val region = SessionStreamDirection.Output.region
        if (!registry.hasLinks(region)) return emptySet()
        val enabled = plugins().filter { it.enabled }.mapTo(HashSet()) { it.id }
        return registry.registrations(region).filter { link ->
            link.form == RegionLinkForm.Program &&
                RegionBehavior.Observe in link.behaviors &&
                link.environmentId == environmentId &&
                link.reaches(environmentId, sessionId) &&
                link.pluginId in enabled &&
                !breaker.isSuspended(link.pluginId, region) &&
                !isPausedInSession(link.pluginId, sessionId)
        }.mapTo(LinkedHashSet()) { it.pluginId }
    }

    /** The chain's links the breaker has not suspended; suspensions change apart from the registry. */
    private fun active(key: ChainKey): List<RegionRegistration> =
        rewriters(key).filterNot {
            breaker.isSuspended(it.pluginId, key.direction.region) || isPausedInSession(it.pluginId, key.sessionId)
        }

    private fun rewriters(key: ChainKey): List<RegionRegistration> {
        val revision = registry.revision.value
        val current = plugins()
        chains[key]?.let { cached ->
            if (cached.revision == revision && cached.plugins === current) return cached.links
        }
        val enabled = current.filter { it.enabled }.associateBy { it.id }
        val environment = environmentOf(key.environmentId)
        val rewriting = when (key.direction) {
            SessionStreamDirection.Input -> setOf(RegionBehavior.ModifyArgs, RegionBehavior.Cancel)
            SessionStreamDirection.Output -> setOf(RegionBehavior.ModifyArgs)
        }
        // Streams have no replacers, so the chain's order is all that resolving decides here.
        val links = registry.chain(key.direction.region) { link ->
            val plugin = enabled[link.pluginId]
            val joins = when (link.form) {
                RegionLinkForm.Program -> link.environmentId == key.environmentId && link.reaches(key.environmentId, key.sessionId)
                // A JS link is one static entry for every environment the plugin applies to.
                is RegionLinkForm.Js -> environment != null && plugin?.appliesTo(environment) == true
                else -> false
            }
            joins && plugin != null && link.behaviors.any { it in rewriting }
        }.links
        chains[key] = CachedChain(revision, current, links)
        return links
    }

    private sealed interface LinkEnd {
        val word: String
        val outcome: HookTraceOutcome

        data object Passed : LinkEnd {
            override val outcome = HookTraceOutcome.Observe
            override val word = "observe"
        }

        class Rewritten(val bytes: ByteArray) : LinkEnd {
            override val outcome = HookTraceOutcome.ModifyArgs
            override val word = "modify-args"
        }

        data object Cancelled : LinkEnd {
            override val outcome = HookTraceOutcome.Cancel
            override val word = "cancel"
        }

        data class Failed(val detail: String, val crashed: Boolean = false) : LinkEnd {
            override val outcome = HookTraceOutcome.Failed
            override val word = "failed: $detail"
        }

        data object TimedOut : LinkEnd {
            override val outcome = HookTraceOutcome.Timeout
            override val word = "timeout"
        }
    }

    private fun judge(
        direction: SessionStreamDirection,
        link: RegionRegistration,
        answer: RpcResult?,
        args: JSONObject,
        contract: RegionContract,
    ): LinkEnd {
        val result = when (answer) {
            null, RpcResult.TimedOut -> return LinkEnd.TimedOut
            RpcResult.Closed -> return LinkEnd.Failed("crash", crashed = true)
            is RpcResult.Error -> return LinkEnd.Failed("error ${answer.error.code}")
            is RpcResult.Ok -> answer.result
        }
        return when (val outcome = parseOutcome(result)) {
            null -> LinkEnd.Failed("no known outcome")
            is InterceptOutcome.Proceed -> {
                val given = outcome.args ?: return LinkEnd.Passed
                if (RegionBehavior.ModifyArgs !in link.behaviors) return LinkEnd.Failed("beyond-registration")
                val problems = contract.argsProblems(args, given)
                if (problems.isNotEmpty()) return LinkEnd.Failed(problems.first().let { "${it.path}: ${it.problem}" })
                val bytes = try {
                    BASE64_DECODER.decode(given.getString("bytes"))
                } catch (e: IllegalArgumentException) {
                    return LinkEnd.Failed("args.bytes: wrong-type")
                }
                if (bytes.size > budgets.maxChunkBytes) LinkEnd.Failed("args.bytes: too-large") else LinkEnd.Rewritten(bytes)
            }
            is InterceptOutcome.Cancel ->
                if (direction == SessionStreamDirection.Input && RegionBehavior.Cancel in link.behaviors) {
                    LinkEnd.Cancelled
                } else {
                    LinkEnd.Failed("beyond-registration")
                }
            is InterceptOutcome.Return -> LinkEnd.Failed("beyond-registration")
        }
    }

    private fun count(sessionId: Long, pluginId: String, direction: SessionStreamDirection, end: LinkEnd) {
        val bySession = counts.getOrPut(sessionId) { ConcurrentHashMap() }
        bySession.compute(pluginId) { _, before ->
            val was = before ?: StreamCounts()
            when (end) {
                is LinkEnd.Rewritten -> if (direction == SessionStreamDirection.Input) {
                    was.copy(inputRewritten = was.inputRewritten + 1)
                } else {
                    was.copy(outputRewritten = was.outputRewritten + 1)
                }
                LinkEnd.Cancelled -> was.copy(inputCancelled = was.inputCancelled + 1)
                is LinkEnd.Failed -> was.copy(failed = was.failed + 1)
                LinkEnd.TimedOut -> was.copy(timedOut = was.timedOut + 1)
                LinkEnd.Passed -> was
            }
        }
    }

    private class LatencyRecorder {
        private var chunks = 0L
        private var totalMs = 0L
        private var maxMs = 0L
        private val recent = ArrayDeque<Long>()

        @Synchronized
        fun add(ms: Long) {
            chunks++
            totalMs += ms
            if (ms > maxMs) maxMs = ms
            recent.addLast(ms)
            if (recent.size > RECENT_SAMPLES) recent.removeFirst()
        }

        @Synchronized
        fun snapshot() = StreamLatency(chunks, totalMs, maxMs, recent.toList())
    }

    private companion object {
        const val RECENT_SAMPLES = 512
        val BASE64: Base64.Encoder = Base64.getEncoder()
        val BASE64_DECODER: Base64.Decoder = Base64.getDecoder()
    }
}
