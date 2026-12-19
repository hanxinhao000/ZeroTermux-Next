package dev.zerotermux.plugins.data

import dev.zerotermux.common.RepairMode
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.data.rpc.RpcResult
import dev.zerotermux.plugins.region.InterceptOutcome
import dev.zerotermux.plugins.region.RegionBehavior
import dev.zerotermux.plugins.region.RegionCallOrigin
import dev.zerotermux.plugins.region.RegionCatalog
import dev.zerotermux.plugins.region.RegionContract
import dev.zerotermux.plugins.region.RegionContracts
import dev.zerotermux.plugins.region.RegionLinkForm
import dev.zerotermux.plugins.region.RegionRegistration
import dev.zerotermux.plugins.region.SessionStreamDirection
import dev.zerotermux.plugins.region.StreamBudgets
import dev.zerotermux.plugins.region.StreamCounts
import dev.zerotermux.plugins.region.StreamLatency
import dev.zerotermux.plugins.region.StreamRewrite
import dev.zerotermux.plugins.region.argsProblems
import dev.zerotermux.plugins.runs.HookTraceOutcome
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * The synchronous links of local sessions' byte streams (protocol 3, 6.9; plan E2, E3, E5):
 * `session.input@1` rewrites or drops what the person sends, `session.output@1` rewrites
 * what the person's screen shows. Only running programs take part, each through
 * `hook/invoke` without `hook/next`, one chunk at a time in chain order; a link that is
 * late, fails or answers outside its registration lets the chunk through as it received it.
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
) {
    private data class ChainKey(val direction: SessionStreamDirection, val environmentId: Long, val sessionId: Long)

    private class CachedChain(val revision: Long, val plugins: List<InstalledPlugin>, val links: List<RegionRegistration>)

    private val chains = ConcurrentHashMap<ChainKey, CachedChain>()

    /** Sessions whose links were bypassed because a queue overflowed, with the registry revision then. */
    private val behind = ConcurrentHashMap<ChainKey, Long>()

    private val counts = ConcurrentHashMap<Long, ConcurrentHashMap<String, StreamCounts>>()

    private val latencies = SessionStreamDirection.entries.associateWith { LatencyRecorder() }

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
        val runner = links()
        if (chain.isEmpty() || runner == null) return StreamRewrite.Bytes(bytes)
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
            val answer = withTimeoutOrNull(budgets.linkMs) { runner.invoke(link.pluginId, environmentId, params) }
            val ms = (System.nanoTime() - linkBegun) / 1_000_000
            val end = judge(direction, link, answer, args, contract)
            count(sessionId, link.pluginId, direction, end)
            breaker.observe(link.pluginId, direction.region, end.outcome)
            log?.invoke("${direction.region} session=$sessionId seq=$seq plugin=${link.pluginId} bytes=${current.size} ms=$ms ${end.word}")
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

    /** What each plugin did to [sessionId]'s streams so far, by plugin id. */
    fun counts(sessionId: Long): Map<String, StreamCounts> = counts[sessionId].orEmpty().toMap()

    /** The session ended: its counts and bypasses go. */
    fun forget(sessionId: Long) {
        counts.remove(sessionId)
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
                link.pluginId in enabled
        }.mapTo(LinkedHashSet()) { it.pluginId }
    }

    /** The chain's links the breaker has not suspended; suspensions change apart from the registry. */
    private fun active(key: ChainKey): List<RegionRegistration> =
        rewriters(key).filterNot { breaker.isSuspended(it.pluginId, key.direction.region) }

    private fun rewriters(key: ChainKey): List<RegionRegistration> {
        val revision = registry.revision.value
        val current = plugins()
        chains[key]?.let { cached ->
            if (cached.revision == revision && cached.plugins === current) return cached.links
        }
        val enabled = current.filter { it.enabled }.mapTo(HashSet()) { it.id }
        val rewriting = when (key.direction) {
            SessionStreamDirection.Input -> setOf(RegionBehavior.ModifyArgs, RegionBehavior.Cancel)
            SessionStreamDirection.Output -> setOf(RegionBehavior.ModifyArgs)
        }
        // Streams have no replacers, so the chain's order is all that resolving decides here.
        val links = registry.chain(key.direction.region) { link ->
            link.form == RegionLinkForm.Program &&
                link.environmentId == key.environmentId &&
                link.reaches(key.environmentId, key.sessionId) &&
                link.pluginId in enabled &&
                link.behaviors.any { it in rewriting }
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

        data class Failed(val detail: String) : LinkEnd {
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
            RpcResult.Closed -> return LinkEnd.Failed("crash")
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
