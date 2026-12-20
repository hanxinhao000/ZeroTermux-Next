package dev.zerotermux.plugins.data

import android.content.Context
import android.util.Log
import dev.zerotermux.plugins.region.RegionId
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
import java.io.File
import java.io.IOException
import java.util.Collections
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/**
 * The hook traces of region calls (protocol 3, section 5.9): one JSON Lines file per region
 * under `filesDir/plugin-hook-traces/`, keeping each plugin's newest [MAX_PER_PLUGIN] traces
 * per region (a trace stays while any plugin in its chain still counts it). Like the run records, the files are app-private, so a plugin cannot read or
 * rewrite what its own hooks did.
 *
 * Writes are queued on a single lane and never block the call that produced the trace; a
 * failed write is logged through [log] and dropped. Reads let an [IOException] reach the
 * caller, and a missing file lists as empty. Lines that do not decode, or name a word this
 * version does not know, are skipped so a newer version's traces do not break older reads.
 */
internal class PluginHookTraces(
    private val dir: File,
    private val log: (tag: String, message: String, error: Throwable?) -> Unit = ::logcatWarningTrace,
) {
    constructor(context: Context) : this(File(context.filesDir, DIR_NAME))

    /** Queues [trace] for writing; the returned [Job] completes once it has landed. */
    fun record(trace: PluginHookTrace): Job = ioScope.launch {
        try {
            appendNow(trace)
        } catch (e: IOException) {
            log(TAG, "hook trace write failed", e)
        }
    }

    /** The traces of [region], newest first. */
    suspend fun listByRegion(region: RegionId): List<PluginHookTrace> =
        withContext(Dispatchers.IO) { readTraces(region).asReversed() }

    /** The trace of call [invocation] in [region], or null once it aged out of the region's file. */
    suspend fun find(region: RegionId, invocation: String): PluginHookTrace? =
        withContext(Dispatchers.IO) { readTraces(region).lastOrNull { it.invocation == invocation } }

    /**
     * The traces in which [pluginId] took part in any region, newest first. Each region keeps
     * its own cap, so this is a filter over the region files rather than a separate store.
     */
    suspend fun listByPlugin(pluginId: String): List<PluginHookTrace> = withContext(Dispatchers.IO) {
        regionFiles()
            .flatMap { file -> readFile(file) }
            .filter { trace -> trace.links.any { it.plugin == pluginId } }
            .sortedByDescending { it.startedAt }
    }

    /** Suspends until every trace queued so far has landed; for tests. */
    internal suspend fun awaitIdle() {
        withContext(serializedIo) { }
    }

    private fun fileFor(region: RegionId): File = File(dir, "$region.jsonl")

    private fun regionFiles(): List<File> =
        dir.listFiles { file -> file.isFile && file.name.endsWith(".jsonl") }?.toList().orEmpty()

    private fun appendNow(trace: PluginHookTrace) {
        val file = fileFor(trace.region)
        val kept = keepNewestPerPlugin(readRawLines(file) + encode(trace))
        writeFileAtomically(file, kept.joinToString("\n", postfix = "\n"))
        written.update { it + 1 }
    }

    private fun readRawLines(file: File): List<String> {
        if (!file.isFile) return emptyList()
        return file.readLines().filter { it.isNotEmpty() }
    }

    private fun readTraces(region: RegionId): List<PluginHookTrace> = readFile(fileFor(region))

    /** File order is oldest to newest; writes keep the file bounded, so reads take it whole. */
    private fun readFile(file: File): List<PluginHookTrace> {
        if (!file.isFile) return emptyList()
        return file.readLines().mapNotNull(::decodeTrace)
    }

    /**
     * Walks [lines] from the newest and keeps a line while any plugin in its chain has fewer
     * than [MAX_PER_PLUGIN] newer kept lines, so a busy plugin cannot push another's traces out
     * of a shared region. Lines that are not JSON are dropped; lines from a newer version stay,
     * because only the plugin names are read here.
     */
    private fun keepNewestPerPlugin(lines: List<String>): List<String> {
        val counts = HashMap<String, Int>()
        val kept = ArrayList<String>()
        for (line in lines.asReversed()) {
            val plugins = participants(line) ?: continue
            if (plugins.none { (counts[it] ?: 0) < MAX_PER_PLUGIN }) continue
            plugins.forEach { counts[it] = (counts[it] ?: 0) + 1 }
            kept += line
        }
        return kept.asReversed()
    }

    /** The plugins of the line's chain; a call with no links counts under the empty name. */
    private fun participants(line: String): Set<String>? {
        return try {
            val links = JSONObject(line).getJSONArray("links")
            val names = HashSet<String>()
            for (index in 0 until links.length()) names += links.getJSONObject(index).getString("plugin")
            names.ifEmpty { setOf("") }
        } catch (e: JSONException) {
            null
        }
    }

    private fun encode(trace: PluginHookTrace): String {
        val obj = JSONObject()
            .put("v", FORMAT_VERSION)
            .put("invocation", trace.invocation)
            .put("region", trace.region.toString())
            .put("environmentId", trace.environmentId)
            .put("origin", trace.origin)
            .put("startedAt", trace.startedAt)
            .put("durationMs", trace.durationMs)
            .put("links", JSONArray().apply { trace.links.forEach { put(encodeLink(it)) } })
            .put("final", encodeFinal(trace.final))
        trace.sessionId?.let { obj.put("sessionId", it) }
        return obj.toString()
    }

    private fun encodeLink(link: HookTraceLink): JSONObject {
        val obj = JSONObject()
            .put("plugin", link.plugin)
            .put("source", link.source.wireName)
            .put("outcome", link.outcome.wireName)
        link.form?.let { obj.put("form", it.wireName) }
        link.order?.let { obj.put("order", it.wireName) }
        link.ownMs?.let { obj.put("ownMs", it) }
        link.skipReason?.let { obj.put("skipReason", it.wireName) }
        link.by?.let { obj.put("by", it) }
        link.failure?.let { obj.put("failure", encodeFailure(it)) }
        if (link.changes.isNotEmpty()) {
            obj.put("changes", JSONArray().apply { link.changes.forEach { put(encodeChange(it)) } })
        }
        return obj
    }

    private fun encodeFailure(failure: HookFailure): JSONObject =
        JSONObject().put("kind", failure.kind.wireName).put("detail", failure.detail)

    /**
     * A value is stored as the JSON it encodes, so the file reads like the protocol example.
     * A cut value cannot be parsed back as JSON, so it is stored as its text, and its own
     * `beforeTruncated` or `afterTruncated` flag says the cut happened; the flags are per value
     * so that a plain string value is never mistaken for a cut one.
     */
    private fun encodeChange(change: HookFieldChange): JSONObject {
        val obj = JSONObject()
            .put("in", change.target.wireName)
            .put("field", change.field)
            .put("before", encodeValue(change.before))
            .put("after", encodeValue(change.after))
        if (change.before.truncated) obj.put("beforeTruncated", true)
        if (change.after.truncated) obj.put("afterTruncated", true)
        if (change.before.truncated || change.after.truncated) obj.put("truncated", true)
        return obj
    }

    private fun encodeValue(value: HookValue): Any =
        if (value.truncated) value.json else JSONTokener(value.json).nextValue()

    private fun encodeFinal(final: HookTraceFinal): JSONObject {
        val obj = JSONObject().put("status", final.status.wireName)
        final.by?.let { obj.put("by", it) }
        final.reason?.let { obj.put("reason", it) }
        final.failureKind?.let { obj.put("failureKind", it.wireName) }
        return obj
    }

    /**
     * Null on a line that is not JSON, misses a field this version needs, or names a word
     * this version does not know. Only [JSONException] is caught; anything else is a bug.
     */
    private fun decodeTrace(line: String): PluginHookTrace? {
        return try {
            val obj = JSONObject(line)
            val region = RegionId.parse(obj.getString("region")) ?: return null
            PluginHookTrace(
                invocation = obj.getString("invocation"),
                region = region,
                environmentId = obj.getLong("environmentId"),
                sessionId = obj.optLongOrNull("sessionId"),
                origin = obj.getString("origin"),
                startedAt = obj.getLong("startedAt"),
                durationMs = obj.getLong("durationMs"),
                links = decodeLinks(obj.getJSONArray("links")) ?: return null,
                final = decodeFinal(obj.getJSONObject("final")) ?: return null,
            )
        } catch (e: JSONException) {
            null
        }
    }

    private fun decodeLinks(array: JSONArray): List<HookTraceLink>? {
        val links = ArrayList<HookTraceLink>(array.length())
        for (index in 0 until array.length()) {
            links += decodeLink(array.getJSONObject(index)) ?: return null
        }
        return Collections.unmodifiableList(links)
    }

    private fun decodeLink(obj: JSONObject): HookTraceLink? {
        val source = HookSource.parse(obj.getString("source")) ?: return null
        val outcome = HookTraceOutcome.parse(obj.getString("outcome")) ?: return null
        val changes = obj.optJSONArray("changes")
        return HookTraceLink(
            plugin = obj.getString("plugin"),
            source = source,
            form = obj.optText("form")?.let { HookForm.parse(it) ?: return null },
            order = obj.optText("order")?.let { HookOrder.parse(it) ?: return null },
            outcome = outcome,
            ownMs = obj.optLongOrNull("ownMs"),
            skipReason = obj.optText("skipReason")?.let { HookSkipReason.parse(it) ?: return null },
            by = obj.optText("by"),
            failure = obj.optJSONObject("failure")?.let { decodeFailure(it) ?: return null },
            changes = if (changes == null) emptyList() else decodeChanges(changes) ?: return null,
        )
    }

    private fun decodeFailure(obj: JSONObject): HookFailure? {
        val kind = HookFailureKind.parse(obj.getString("kind")) ?: return null
        return HookFailure(kind, obj.getString("detail"))
    }

    private fun decodeChanges(array: JSONArray): List<HookFieldChange>? {
        val changes = ArrayList<HookFieldChange>(array.length())
        for (index in 0 until array.length()) {
            val obj = array.getJSONObject(index)
            val target = HookChangeTarget.parse(obj.getString("in")) ?: return null
            changes += HookFieldChange(
                target = target,
                field = obj.getString("field"),
                before = decodeValue(obj, "before", cut = obj.optBoolean("beforeTruncated", false)),
                after = decodeValue(obj, "after", cut = obj.optBoolean("afterTruncated", false)),
            )
        }
        return changes
    }

    /** The inverse of [encodeValue]: a cut value is stored as text, any other as native JSON. */
    private fun decodeValue(obj: JSONObject, key: String, cut: Boolean): HookValue {
        val raw = obj.get(key)
        return if (cut) {
            HookValue(raw.toString(), truncated = true)
        } else {
            HookValue(valueText(raw), truncated = false)
        }
    }

    /** A parsed JSON value written back as its text; strings need quoting, the rest print as JSON. */
    private fun valueText(raw: Any): String = when (raw) {
        is String -> JSONObject.quote(raw)
        JSONObject.NULL -> "null"
        else -> raw.toString()
    }

    private fun decodeFinal(obj: JSONObject): HookTraceFinal? {
        val status = HookFinalStatus.parse(obj.getString("status")) ?: return null
        val failureKind = obj.optText("failureKind")
            ?.let { HookFailureKind.parse(it) ?: return null }
        return HookTraceFinal(
            status = status,
            by = obj.optText("by"),
            reason = obj.optText("reason"),
            failureKind = failureKind,
        )
    }

    private fun JSONObject.optText(key: String): String? =
        if (!has(key) || isNull(key)) null else optString(key).ifEmpty { null }

    private fun JSONObject.optLongOrNull(key: String): Long? =
        if (!has(key) || isNull(key)) null else getLong(key)

    internal companion object {
        /** Protocol 3 section 5.9: the newest 100 calls of each plugin in each region. */
        const val MAX_PER_PLUGIN = 100
        private const val TAG = "PluginHookTraces"
        private const val DIR_NAME = PLUGIN_HOOK_TRACES_DIR
        private const val FORMAT_VERSION = 1

        /**
         * One lane for every instance, so trace writes serialize process-wide and [awaitIdle]
         * can use the same view as a barrier.
         */
        private val serializedIo = Dispatchers.IO.limitedParallelism(1)
        private val ioScope = CoroutineScope(SupervisorJob() + serializedIo)

        private val written = MutableStateFlow(0L)

        /** Counts every trace written in this process, so a page showing traces can read them again. */
        val revision: StateFlow<Long> = written.asStateFlow()
    }
}

/** The directory under the app's files directory that holds [PluginHookTraces]. */
internal const val PLUGIN_HOOK_TRACES_DIR = "plugin-hook-traces"

/** The production log for [PluginHookTraces]: a warning to logcat. */
private fun logcatWarningTrace(tag: String, message: String, error: Throwable?) {
    if (error == null) Log.w(tag, message) else Log.w(tag, message, error)
}
