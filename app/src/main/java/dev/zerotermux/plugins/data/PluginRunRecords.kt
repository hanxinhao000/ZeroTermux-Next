package dev.zerotermux.plugins.data

import android.content.Context
import android.util.Log
import dev.zerotermux.plugins.PluginKind
import dev.zerotermux.plugins.ScriptFailureKind
import dev.zerotermux.plugins.failureId
import dev.zerotermux.plugins.isPluginId
import dev.zerotermux.plugins.runs.PluginRunOutcome
import dev.zerotermux.plugins.runs.PluginRunRecord
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject

/**
 * The on-device run records of plugin script calls: the most recent [MAX_RECORDS]
 * finished calls per plugin, one JSON Lines file each under
 * `filesDir/plugin-run-records/` — app-private and never bound into an environment,
 * unlike the plugin data directory scripts can write, so a plugin cannot read or
 * rewrite its own history. Records exist so a plugin developer can see what ran, how
 * it ended and what the script complained about without logcat.
 *
 * Writes never block the caller: [append] — and [end], which delegates to it — enqueues
 * the record on a process-wide single-lane dispatcher shared by every instance, so
 * concurrent calls from [PluginRuntime], [PluginTasks], [PluginServiceManager] and the
 * app layer can neither interleave nor lose records. Each write rewrites the plugin's
 * whole file through a temp file and an atomic rename, which keeps every read a
 * consistent snapshot and bounds the file at [MAX_RECORDS] lines; [clear] queues on the
 * same lane behind pending writes, which is also what the uninstall wiring calls.
 *
 * [recordBodies] is true only in debug builds: then [begin] keeps the encoded request
 * and [end] the response, each truncated to [BODY_CHARS]. Release builds pass false and
 * the bodies are dropped before they can reach the file, so user data never lands in a
 * record the user might share.
 *
 * Failure reporting follows the boundary each call sits on: reads ([list], [export]) let
 * an [IOException] reach the caller — a missing file is the only "no records" — while a
 * failed write is logged through [log] and dropped, because recording must never break
 * the script call that produced it. [log] defaults to logcat; tests substitute a recorder.
 */
internal class PluginRunRecords(
    private val dir: File,
    private val recordBodies: Boolean,
    private val log: (tag: String, message: String, error: Throwable?) -> Unit = ::logcatWarning,
) {
    constructor(context: Context, recordBodies: Boolean) : this(
        File(context.filesDir, DIR_NAME),
        recordBodies,
    )

    /**
     * Starts timing one call and returns the handle [end] completes. [request] is the
     * encoded request body; it is kept only when this store records bodies. Performs no
     * I/O, so it is cheap enough to call on the script path.
     */
    fun begin(
        pluginId: String,
        kind: PluginKind,
        contributionId: String?,
        environmentId: Long,
        request: String? = null,
    ): PluginRunCall {
        return PluginRunCall(
            pluginId = pluginId,
            kind = kind,
            contributionId = contributionId,
            environmentId = environmentId,
            startedAt = System.currentTimeMillis(),
            startedNanos = System.nanoTime(),
            request = if (recordBodies) request?.truncateHead() else null,
        )
    }

    /**
     * Finishes [call] and queues its record; returns the write's [Job] — tests join it,
     * production ignores it. [outcome] says how the call ended; [failureKind] is the
     * transport-side [ScriptFailureKind] for [PluginRunOutcome.Failed] — null for the
     * script's own `ok: false` refusal or a launch failure — [exitCode] the process
     * status when one was reached, [error] the script's declared error text,
     * [stderrTail] the tail of its standard error and [response] the response body
     * (debug builds only, truncated). Call once per [begin].
     */
    fun end(
        call: PluginRunCall,
        outcome: PluginRunOutcome,
        failureKind: ScriptFailureKind? = null,
        exitCode: Int? = null,
        error: String? = null,
        stderrTail: String = "",
        response: String? = null,
    ): Job = append(
        PluginRunRecord(
            pluginId = call.pluginId,
            kind = call.kind,
            contributionId = call.contributionId,
            environmentId = call.environmentId,
            startedAt = call.startedAt,
            durationMs = (System.nanoTime() - call.startedNanos) / NANOS_PER_MS,
            outcome = outcome,
            failureKind = failureKind,
            exitCode = exitCode,
            error = error?.take(ERROR_CHARS),
            stderrTail = stderrTail.takeLast(STDERR_TAIL_CHARS),
            request = call.request,
            response = if (recordBodies) response?.truncateHead() else null,
        ),
    )

    /**
     * Queues one finished call's record without the begin/end pairing — for paths that
     * learn the outcome without a [PluginRunCall], like a session run whose exit the
     * terminal reported. Same lane, same bounds and body rule as [end]. An [IOException]
     * while writing is logged and the record dropped; the returned [Job] always completes.
     */
    fun append(record: PluginRunRecord): Job = ioScope.launch {
        try {
            appendNow(record)
        } catch (e: IOException) {
            log(TAG, "run record write failed", e)
        }
    }

    /**
     * The plugin's records, newest first — at most [MAX_RECORDS]. Corrupt lines and
     * records written by a newer version (unknown kind or outcome words) are skipped
     * rather than failing the listing. A missing file lists as empty; an existing file
     * that cannot be read throws [IOException].
     */
    suspend fun list(pluginId: String): List<PluginRunRecord> =
        withContext(Dispatchers.IO) { readRecords(pluginId).asReversed() }

    /**
     * Deletes the plugin's whole record file — the interface's "clear records" action
     * and what the uninstall wiring calls. Queued behind pending writes on the shared
     * lane, so a record enqueued before this call cannot survive it. Idempotent.
     */
    suspend fun clear(pluginId: String) {
        withContext(serializedIo) {
            fileFor(pluginId)?.delete()
        }
    }

    /**
     * The plugin's records as shareable text for a developer debugging a plugin: a
     * header, then one block per record, newest first. Null when nothing is recorded,
     * so callers can hide the action. Bodies appear only when this store records them.
     * Same read rule as [list]: missing file is null, an unreadable one throws
     * [IOException].
     */
    suspend fun export(pluginId: String): String? = withContext(Dispatchers.IO) {
        val records = readRecords(pluginId).asReversed()
        if (records.isEmpty()) null else exportText(pluginId, records)
    }

    /** Suspends until every record queued so far has landed; for tests. */
    internal suspend fun awaitIdle() {
        withContext(serializedIo) { }
    }

    private fun fileFor(pluginId: String): File? =
        if (isPluginId(pluginId)) File(dir, "$pluginId.jsonl") else null

    private fun appendNow(record: PluginRunRecord) {
        val file = fileFor(record.pluginId)
        if (file == null) {
            log(TAG, "run record dropped: unsafe plugin id '${record.pluginId}'", null)
            return
        }
        // append() is public for paths that build records by hand; the body rule still
        // applies here so a caller cannot smuggle bodies into a release build's file.
        val stored = if (recordBodies) record else record.copy(request = null, response = null)
        val kept = (readRawLines(file) + encode(stored)).takeLast(MAX_RECORDS)
        writeFileAtomically(file, kept.joinToString("\n", postfix = "\n"))
    }

    private fun readRawLines(file: File): List<String> {
        if (!file.isFile) return emptyList()
        return file.readLines().filter { it.isNotEmpty() }
    }

    /** File order is oldest to newest; the cap keeps the newest even for a foreign file. */
    private fun readRecords(pluginId: String): List<PluginRunRecord> {
        val file = fileFor(pluginId) ?: return emptyList()
        if (!file.isFile) return emptyList()
        return file.readLines()
            .mapNotNull(::decodeRecord)
            .takeLast(MAX_RECORDS)
    }

    private fun encode(record: PluginRunRecord): String {
        val obj = JSONObject()
            .put("v", FORMAT_VERSION)
            .put("pluginId", record.pluginId)
            .put("kind", record.kind.wireName)
            .put("environmentId", record.environmentId)
            .put("startedAt", record.startedAt)
            .put("durationMs", record.durationMs)
            .put("outcome", record.outcome.wireName)
            .put("stderrTail", record.stderrTail)
        record.contributionId?.let { obj.put("contributionId", it) }
        record.failureKind?.let { obj.put("failureKind", it.name) }
        record.exitCode?.let { obj.put("exitCode", it) }
        record.error?.let { obj.put("error", it) }
        record.request?.let { obj.put("request", it) }
        record.response?.let { obj.put("response", it) }
        return obj.toString()
    }

    /**
     * Null on a line that is not JSON, misses a field this version needs, or names a
     * kind or outcome this version does not know. Writes go through a temp file and an
     * atomic rename, so a half line cannot occur; the only tolerated drift is a newer
     * version's fields and enum words. Only [JSONException] is caught — anything else
     * is a bug and must surface.
     */
    private fun decodeRecord(line: String): PluginRunRecord? {
        return try {
            val obj = JSONObject(line)
            val kind = PluginKind.entries.firstOrNull { it.wireName == obj.getString("kind") }
                ?: return null
            val outcome = PluginRunOutcome.parse(obj.getString("outcome")) ?: return null
            PluginRunRecord(
                pluginId = obj.getString("pluginId"),
                kind = kind,
                contributionId = obj.optText("contributionId"),
                environmentId = obj.getLong("environmentId"),
                startedAt = obj.getLong("startedAt"),
                durationMs = obj.getLong("durationMs"),
                outcome = outcome,
                failureKind = obj.optText("failureKind")
                    ?.let { name -> ScriptFailureKind.entries.firstOrNull { it.name == name } },
                exitCode = obj.optIntOrNull("exitCode"),
                error = obj.optText("error"),
                stderrTail = obj.optText("stderrTail") ?: "",
                request = obj.optText("request"),
                response = obj.optText("response"),
            )
        } catch (e: JSONException) {
            null
        }
    }

    private fun JSONObject.optText(key: String): String? =
        if (!has(key) || isNull(key)) null else optString(key).ifEmpty { null }

    private fun JSONObject.optIntOrNull(key: String): Int? =
        if (!has(key) || isNull(key)) null else getInt(key)

    private fun exportText(pluginId: String, records: List<PluginRunRecord>): String {
        val time = SimpleDateFormat(TIMESTAMP_PATTERN, Locale.US)
            .apply { timeZone = TimeZone.getDefault() }
        return buildString {
            appendLine("ZeroTermux plugin run records")
            appendLine("plugin: $pluginId")
            appendLine("exported: ${time.format(Date())}")
            appendLine("${records.size} records, newest first")
            records.forEachIndexed { index, record ->
                appendLine()
                appendLine("[${index + 1}] ${time.format(Date(record.startedAt))}")
                appendLine("    kind: ${record.kind.wireName}")
                record.contributionId?.let { appendLine("    contribution: $it") }
                appendLine("    environment: ${record.environmentId}")
                appendLine("    duration: ${formatDuration(record.durationMs)}")
                append("    result: ${record.outcome.wireName}")
                record.failureKind?.let { append(" (${it.failureId})") }
                record.exitCode?.let { append(" exit=$it") }
                appendLine()
                record.error?.let { appendField(this, "error", it) }
                if (record.stderrTail.isNotEmpty()) {
                    appendLine("    stderr (tail):")
                    append(record.stderrTail.prependIndent("        "))
                    if (!record.stderrTail.endsWith("\n")) appendLine()
                }
                record.request?.let { appendField(this, "request", it) }
                record.response?.let { appendField(this, "response", it) }
            }
        }
    }

    /** One `    label: value` line; value lines after the first indent to align under it. */
    private fun appendField(out: StringBuilder, label: String, value: String) {
        out.append("    ").append(label).append(": ")
        val lines = value.lines()
        out.append(lines.first())
        lines.drop(1).forEach { out.append("\n        ").append(it) }
        out.append('\n')
    }

    private fun formatDuration(ms: Long): String = when {
        ms < 1_000 -> "$ms ms"
        ms < 60_000 -> String.format(Locale.US, "%.1f s", ms / 1_000.0)
        ms < 3_600_000 -> "${ms / 60_000} min ${(ms % 60_000) / 1_000} s"
        else -> "${ms / 3_600_000} h ${(ms % 3_600_000) / 60_000} min"
    }

    private fun String.truncateHead(): String =
        if (length <= BODY_CHARS) this else take(BODY_CHARS) + TRUNCATED

    companion object {
        /**
         * Records kept per plugin. 50 covers a debugging session — repeated failures
         * stay visible — while bounding a plugin's file at 50 lines; the field caps
         * below keep a typical file in the hundreds of kilobytes.
         */
        internal const val MAX_RECORDS = 50

        /**
         * Standard-error tail kept per record, in characters: a quarter of the
         * runner's 64 KB pipe cap ([PluginScriptProtocol.STDERR_TAIL_BYTES]). The
         * error sits at the end of stderr, so the tail is what matters; 16K chars
         * covers a full traceback while keeping 50 records near half a megabyte.
         */
        internal const val STDERR_TAIL_CHARS = 16 * 1_024

        /** Head kept of each debug request/response body, in characters. */
        internal const val BODY_CHARS = 8 * 1_024

        /** Cap for the script's declared error text, in characters. */
        internal const val ERROR_CHARS = 1_000

        private const val TAG = "PluginRunRecords"
        private const val DIR_NAME = "plugin-run-records"
        private const val FORMAT_VERSION = 1
        internal const val TMP_SUFFIX = ".tmp"
        private const val TIMESTAMP_PATTERN = "yyyy-MM-dd HH:mm:ss.SSS Z"
        private const val NANOS_PER_MS = 1_000_000L
        private const val TRUNCATED = "...[truncated]"

        /**
         * Every instance shares one single-lane view of the IO dispatcher: record
         * writes serialize process-wide no matter how many stores callers build, and
         * [awaitIdle] can use the same view as a barrier.
         */
        private val serializedIo = Dispatchers.IO.limitedParallelism(1)
        private val ioScope = CoroutineScope(SupervisorJob() + serializedIo)
    }
}

/**
 * The open end of a [PluginRunRecords.begin] call: everything needed to finish the
 * record later. Held by the caller while the script runs; [PluginRunRecords.end]
 * consumes it. Not thread-safe — one call, one end, on the thread that owns it.
 */
internal class PluginRunCall internal constructor(
    val pluginId: String,
    val kind: PluginKind,
    val contributionId: String?,
    val environmentId: Long,
    val startedAt: Long,
    internal val startedNanos: Long,
    internal val request: String?,
)

/** Temp file plus rename in the same directory, so readers never see half a file. */
internal fun writeFileAtomically(file: File, content: String) {
    file.parentFile?.mkdirs()
    val tmp = File(file.parentFile, file.name + PluginRunRecords.TMP_SUFFIX)
    try {
        tmp.writeText(content)
        moveIntoPlace(tmp, file)
    } finally {
        if (tmp.exists()) tmp.delete()
    }
}

private fun moveIntoPlace(tmp: File, target: File) {
    try {
        Files.move(
            tmp.toPath(), target.toPath(),
            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
        )
    } catch (e: AtomicMoveNotSupportedException) {
        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }
}

/** The production [PluginRunRecords.log]: a warning to logcat. */
private fun logcatWarning(tag: String, message: String, error: Throwable?) {
    if (error == null) Log.w(tag, message) else Log.w(tag, message, error)
}
