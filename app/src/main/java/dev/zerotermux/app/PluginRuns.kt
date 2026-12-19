package dev.zerotermux.app

import dev.zerotermux.plugins.region.RegionCallOrigin
import android.content.Context
import android.util.Log
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.environment.data.EnvironmentBackend
import dev.zerotermux.environment.data.uiLocaleTag
import dev.zerotermux.plugins.BackgroundScriptResult
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PluginKind
import dev.zerotermux.plugins.PluginRequest
import dev.zerotermux.plugins.PluginRun
import dev.zerotermux.plugins.PluginRunMode
import dev.zerotermux.plugins.PluginRunProgress
import dev.zerotermux.plugins.PluginRunResult
import dev.zerotermux.plugins.PluginRunStart
import dev.zerotermux.plugins.PluginRunState
import dev.zerotermux.plugins.PluginScriptEvent
import dev.zerotermux.plugins.PluginSessionContext
import dev.zerotermux.plugins.PluginTerminalContext
import dev.zerotermux.plugins.ScriptFailureKind
import dev.zerotermux.plugins.data.PluginDirs
import dev.zerotermux.plugins.data.PluginRunStore
import dev.zerotermux.plugins.data.PluginRuntime
import dev.zerotermux.plugins.data.environmentChangeRefusal
import dev.zerotermux.plugins.data.PluginScriptProtocol
import dev.zerotermux.plugins.data.PluginScriptRunner
import dev.zerotermux.plugins.host.data.PluginHostChannel
import dev.zerotermux.plugins.runs.PluginRunOutcome
import dev.zerotermux.plugins.runs.PluginRunRecord
import dev.zerotermux.terminal.data.SessionHost
import dev.zerotermux.terminal.data.SessionOverride

/**
 * The app-level registry of user-triggered plugin script runs (plugin protocol 2, spec §5).
 * A `background` run is a detached process whose progress, status and terminal state stay
 * observable here after the panel or page that started it is gone; `cancel` sends SIGTERM
 * and escalates to SIGKILL after the grace period. A `session` run opens a real terminal
 * session in the environment; its record finishes when the session's process exits and the
 * exit code is readable through the session itself.
 *
 * Records persist in SharedPreferences so a run still going when the process was killed
 * comes back as [PluginRunResult.Interrupted] on the next launch. The registry lives as long
 * as the view model; the processes themselves live on the runner's own scope.
 */
internal class PluginRuns(
    context: Context,
    private val scope: CoroutineScope,
    private val runtime: PluginRuntime,
    private val backend: EnvironmentBackend,
    private val sessions: SessionHost,
    /** Spawns the session's transport; the real launch honors the pinned override. */
    private val ensureTransport: (TerminalSession, LinuxEnvironment, RuntimeProfile?) -> Unit,
) {
    private val store = PluginRunStore(context)
    private val appContext = context.applicationContext

    private val _runs = MutableStateFlow<Map<String, PluginRun>>(emptyMap())

    /** Every run the registry knows, keyed by run id; finished entries stay for the interface to consume. */
    val runs: StateFlow<Map<String, PluginRun>> = _runs

    private val calls = mutableMapOf<String, PluginScriptRunner.BackgroundScriptCall>()
    private val sessionIds = mutableMapOf<String, Long>()
    private val cancelled = mutableSetOf<String>()
    private var nextId = store.nextId()

    /**
     * Set when the stored records cannot be decoded at all. While it is, [persist] stays
     * frozen — saving the in-memory map would overwrite bytes this session could not
     * read — and lifts on the next launch once the stored value decodes again.
     */
    private var runsUnreadable = false

    init {
        restore()
    }

    /** Starts [script] as a run of [kind]; see [PluginRunMode] for what each mode does. */
    suspend fun start(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        kind: PluginKind,
        script: String,
        values: Map<String, Any?> = emptyMap(),
        mode: PluginRunMode,
        title: LocalizedText?,
        contributionId: String,
        terminal: PluginTerminalContext? = null,
        session: PluginSessionContext? = null,
    ): PluginRunStart {
        val runId = "run-${nextId++}"
        if (!runsUnreadable) {
            store.save(PluginRunRecordCodec.encode(_runs.value), nextId)
        }
        val request = runtime.pluginRequest(environment, profile, kind, values, terminal, session)
        return try {
            when (mode) {
                PluginRunMode.Background -> startBackground(runId, plugin, environment, profile, kind, script, request, title, contributionId)
                PluginRunMode.Session -> startSession(runId, plugin, environment, profile, kind, script, request, title, contributionId)
            }
        } catch (e: IOException) {
            // Launch errors are internal; the interface words the failure itself.
            PluginRunStart.Failed(kind = null, message = null)
        } catch (e: RuntimeException) {
            PluginRunStart.Failed(kind = null, message = null)
        }
    }

    /** The run's spec on the IO dispatcher; null when the environment cannot host scripts. */
    private suspend fun specFor(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        script: String,
        request: PluginRequest,
        requestFile: String? = null,
        extraEnv: Map<String, String> = emptyMap(),
    ) = withContext(Dispatchers.IO) {
        runtime.scriptSpec(
            plugin, environment, profile, script,
            PluginScriptProtocol.environmentVariables(request) + extraEnv, requestFile,
        )
    }

    /**
     * Suspends until the run reaches a terminal state and returns its result; null when the
     * run is unknown or still going. For callers that need the outcome inline, like a panel
     * submit; everyone else watches [runs] instead.
     */
    suspend fun awaitResult(runId: String): PluginRunResult? {
        while (true) {
            val run = _runs.value[runId] ?: return null
            val state = run.state
            if (state is PluginRunState.Finished) return state.result
            delay(POLL_MS)
        }
    }

    /**
     * Asks the run to stop: a background run's process tree gets SIGTERM then SIGKILL; a
     * session run's process is ended and the session stays as an ended tab. Idempotent.
     */
    fun cancel(runId: String) {
        synchronized(this) {
            calls[runId]?.cancel()
            sessionIds[runId]?.let { sessions.close(it) }
            cancelled += runId
        }
        // A background run's awaiter flips its state; a session run's watcher does the same.
    }

    fun run(runId: String): PluginRun? = _runs.value[runId]

    // -- background ---------------------------------------------------------

    private suspend fun startBackground(
        runId: String,
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        kind: PluginKind,
        script: String,
        request: PluginRequest,
        title: LocalizedText?,
        contributionId: String,
    ): PluginRunStart {
        val requestJson = PluginScriptProtocol.encodeRequest(request)
        val runCall = runtime.runRecords?.begin(plugin.id, kind, contributionId, environment.id, requestJson)
        var channel: PluginHostChannel? = null
        val spec = try {
            val (opened, hostEnv) = withContext(Dispatchers.IO) {
                runtime.openHostChannel(plugin, environment)
            }
            channel = opened
            specFor(plugin, environment, profile, script, request, extraEnv = hostEnv)
        } catch (e: IOException) {
            channel?.close()
            runCall?.let { runtime.runRecords?.end(it, PluginRunOutcome.Failed, error = e.message) }
            return PluginRunStart.Failed(kind = null, message = null)
        } catch (e: RuntimeException) {
            channel?.close()
            runCall?.let { runtime.runRecords?.end(it, PluginRunOutcome.Failed, error = e.message) }
            return PluginRunStart.Failed(kind = null, message = null)
        }
        if (spec == null) {
            channel.close()
            runCall?.let { runtime.runRecords?.end(it, PluginRunOutcome.Failed, error = "unsupported") }
            return PluginRunStart.Unsupported
        }
        return try {
            val call = PluginScriptRunner.startBackground(
                spec, requestJson,
            ) { event ->
                onEvent(runId, event)
            }
            putRun(
                PluginRun(
                    id = runId, pluginId = plugin.id, contributionId = contributionId,
                    environmentId = environment.id, kind = kind, mode = PluginRunMode.Background,
                    title = title, startedAt = System.currentTimeMillis(),
                ),
            )
            synchronized(this) { calls[runId] = call }
            scope.launch {
                try {
                    when (val result = call.await()) {
                        is BackgroundScriptResult.Responded -> {
                            // `ok: false` is still a response; it maps to a refusal, not a transport failure.
                            val response = result.response
                            // The same gate foreground calls apply: a plugin that may not modify
                            // the environment gets its whole response treated as invalid.
                            val refusal = response.environment?.let { environmentChangeRefusal(plugin, environment) }
                            if (refusal != null) {
                                Log.w(RUNS_TAG, "plugin=${plugin.id} kind=${kind.wireName} environment change refused: $refusal")
                            }
                            runCall?.let {
                                runtime.runRecords?.end(
                                    it,
                                    if (response.ok && refusal == null) PluginRunOutcome.Succeeded else PluginRunOutcome.Failed,
                                    failureKind = if (refusal != null) ScriptFailureKind.InvalidJson else null,
                                    exitCode = if (response.ok && refusal == null) 0 else null,
                                    error = refusal ?: if (response.ok) null else response.error,
                                    response = PluginScriptProtocol.encodeResponse(response),
                                )
                            }
                            val notifyRefused = channel.notifyRefused
                            val runResult = when {
                                refusal != null -> PluginRunResult.Failed(ScriptFailureKind.InvalidJson, null, null, notifyRefused)
                                response.ok -> PluginRunResult.Succeeded(
                                    response.message, response.open, response.apply, response.environment,
                                    values = response.values, page = response.page, close = response.close,
                                    items = response.items, options = response.options, notifyRefused = notifyRefused,
                                )
                                else -> PluginRunResult.Failed(
                                    kind = null, message = response.error, open = response.open, notifyRefused = notifyRefused,
                                )
                            }
                            finish(runId) {
                                it.copy(
                                    state = PluginRunState.Finished(runResult),
                                    finishedAt = System.currentTimeMillis(),
                                )
                            }
                        }
                        is BackgroundScriptResult.Failed -> {
                            runCall?.let {
                                runtime.runRecords?.end(
                                    it,
                                    PluginRunOutcome.Failed,
                                    failureKind = result.failure.kind,
                                    exitCode = result.failure.exitCode,
                                    error = result.failure.response?.error ?: result.failure.detail,
                                    stderrTail = result.failure.stderrTail,
                                    response = result.failure.response?.let(PluginScriptProtocol::encodeResponse),
                                )
                            }
                            finish(runId) {
                                it.copy(
                                    state = PluginRunState.Finished(
                                        PluginRunResult.Failed(
                                            kind = result.failure.kind,
                                            message = result.failure.response?.error ?: result.failure.detail,
                                            open = result.failure.response?.open,
                                            notifyRefused = channel.notifyRefused,
                                        ),
                                    ),
                                    finishedAt = System.currentTimeMillis(),
                                )
                            }
                        }
                        BackgroundScriptResult.Cancelled -> {
                            runCall?.let { runtime.runRecords?.end(it, PluginRunOutcome.Cancelled) }
                            finish(runId) {
                                it.copy(
                                    state = PluginRunState.Finished(PluginRunResult.Cancelled),
                                    finishedAt = System.currentTimeMillis(),
                                )
                            }
                        }
                    }
                } finally {
                    channel.close()
                }
            }
            PluginRunStart.Started(runId)
        } catch (e: IOException) {
            channel.close()
            runCall?.let { runtime.runRecords?.end(it, PluginRunOutcome.Failed, error = e.message) }
            PluginRunStart.Failed(kind = null, message = null)
        } catch (e: RuntimeException) {
            channel.close()
            runCall?.let { runtime.runRecords?.end(it, PluginRunOutcome.Failed, error = e.message) }
            PluginRunStart.Failed(kind = null, message = null)
        }
    }

    private fun onEvent(runId: String, event: PluginScriptEvent) {
        update(runId) { run ->
            when (event) {
                is PluginScriptEvent.Progress -> run.copy(
                    progress = event.value?.let(PluginRunProgress::Fraction) ?: PluginRunProgress.Indeterminate,
                )
                is PluginScriptEvent.Status -> run.copy(status = event.text)
                // `open` on an event belongs to services (spec §8); run results carry their own.
                is PluginScriptEvent.Open -> run
            }
        }
    }

    // -- session ------------------------------------------------------------

    private suspend fun startSession(
        runId: String,
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        kind: PluginKind,
        script: String,
        request: PluginRequest,
        title: LocalizedText?,
        contributionId: String,
    ): PluginRunStart {
        // The request travels on a file: the session's stdin is the terminal itself.
        val dataDir = File(appContext.filesDir, "${PluginDirs.DATA}/${plugin.id}")
        if (!dataDir.isDirectory && !dataDir.mkdirs()) {
            return PluginRunStart.Failed(kind = null, message = null)
        }
        val requestFile = File(dataDir, ".run-request-$runId.json")
        try {
            requestFile.writeText(PluginScriptProtocol.encodeRequest(request))
        } catch (e: IOException) {
            return PluginRunStart.Failed(kind = null, message = null)
        }
        var channel: PluginHostChannel? = null
        val spec = try {
            val (opened, hostEnv) = withContext(Dispatchers.IO) {
                runtime.openHostChannel(plugin, environment)
            }
            channel = opened
            specFor(
                plugin, environment, profile, script, request,
                requestFile = requestFile.name, extraEnv = hostEnv,
            )
        } catch (e: IOException) {
            channel?.close()
            requestFile.delete()
            return PluginRunStart.Failed(kind = null, message = null)
        } catch (e: RuntimeException) {
            channel?.close()
            requestFile.delete()
            return PluginRunStart.Failed(kind = null, message = null)
        }
        if (spec == null) {
            channel.close()
            requestFile.delete()
            return PluginRunStart.Unsupported
        }
        val sessionTitle = title?.let { resolveTitle(it) }
        val sessionId = backend.newSession(environment.id, sessionTitle, RegionCallOrigin.Plugin)
            ?: run {
                channel.close()
                requestFile.delete()
                return PluginRunStart.Failed(kind = null, message = null)
            }
        sessions.setOverride(
            sessionId,
            SessionOverride(spec) {
                channel.close()
                requestFile.delete()
            },
        )
        val record = backend.snapshot.value.terminals.find { it.id == sessionId }
        if (record != null) {
            // Spawning the pty blocks; the registry's callers sit on the main dispatcher.
            // terminalTransport reports a failed launch as an ended transport, not a throw.
            withContext(Dispatchers.IO) {
                ensureTransport(record, environment, profile)
            }
        }
        putRun(
            PluginRun(
                id = runId, pluginId = plugin.id, contributionId = contributionId,
                environmentId = environment.id, kind = kind, mode = PluginRunMode.Session,
                title = title, sessionId = sessionId, startedAt = System.currentTimeMillis(),
            ),
        )
        synchronized(this) { sessionIds[runId] = sessionId }
        watchSession(runId, sessionId)
        return PluginRunStart.Started(runId)
    }

    /** Polls the session's exit status; the record outlives the process so the code stays readable. */
    private fun watchSession(runId: String, sessionId: Long) {
        scope.launch {
            var lastCode: Int? = null
            while (true) {
                lastCode = sessions.exitCode(sessionId) ?: lastCode
                val record = backend.snapshot.value.terminals.find { it.id == sessionId }
                val done = lastCode != null || record == null
                if (done) {
                    val now = System.currentTimeMillis()
                    finish(runId) { run ->
                        val exitCode = lastCode ?: record?.exitCode
                        val result = if (runId in cancelled) {
                            PluginRunResult.Cancelled
                        } else {
                            PluginRunResult.SessionEnded(exitCode)
                        }
                        val outcome = when (result) {
                            PluginRunResult.Cancelled -> PluginRunOutcome.Cancelled
                            is PluginRunResult.SessionEnded ->
                                if (result.exitCode == 0) PluginRunOutcome.Succeeded else PluginRunOutcome.Failed
                            else -> PluginRunOutcome.Failed
                        }
                        runtime.runRecords?.append(
                            PluginRunRecord(
                                pluginId = run.pluginId,
                                kind = run.kind,
                                contributionId = run.contributionId,
                                environmentId = run.environmentId,
                                startedAt = run.startedAt,
                                durationMs = (now - run.startedAt).coerceAtLeast(0L),
                                outcome = outcome,
                                failureKind = if (outcome == PluginRunOutcome.Failed) ScriptFailureKind.ExitCode else null,
                                exitCode = exitCode,
                            ),
                        )
                        run.copy(
                            state = PluginRunState.Finished(result),
                            finishedAt = now,
                        )
                    }
                    return@launch
                }
                delay(POLL_MS)
            }
        }
    }

    // -- registry plumbing ----------------------------------------------------

    private fun putRun(run: PluginRun) {
        _runs.value = _runs.value + (run.id to run)
        persist()
    }

    private fun update(runId: String, transform: (PluginRun) -> PluginRun) {
        val current = _runs.value[runId] ?: return
        val updated = transform(current)
        if (updated != current) {
            _runs.value = _runs.value + (runId to updated)
            persist()
        }
    }

    private fun finish(runId: String, transform: (PluginRun) -> PluginRun) {
        update(runId, transform)
        synchronized(this) {
            calls.remove(runId)
            sessionIds.remove(runId)
            cancelled -= runId
        }
    }

    private fun resolveTitle(title: LocalizedText): String =
        title.resolve(uiLocaleTag(appContext))

    // -- persistence ----------------------------------------------------------

    /** Loads the saved records; anything still Running died with the last process. */
    private fun restore() {
        when (val decoded = PluginRunRecordCodec.decode(store.loadRuns())) {
            is PluginRunRecordCodec.Decoded.Loaded -> {
                _runs.value = decoded.runs
                decoded.runs.values.forEach { run ->
                    val finished = run.state as? PluginRunState.Finished
                    if (finished?.result == PluginRunResult.Interrupted) {
                        runtime.runRecords?.append(
                            PluginRunRecord(
                                pluginId = run.pluginId,
                                kind = run.kind,
                                contributionId = run.contributionId,
                                environmentId = run.environmentId,
                                startedAt = run.startedAt,
                                durationMs = ((run.finishedAt ?: System.currentTimeMillis()) - run.startedAt).coerceAtLeast(0L),
                                outcome = PluginRunOutcome.Interrupted,
                            ),
                        )
                    }
                }
            }
            // The unreadable bytes stay on disk: persist() is frozen while
            // [runsUnreadable] is set, so the next save cannot overwrite what this
            // session could not read.
            PluginRunRecordCodec.Decoded.Unreadable -> runsUnreadable = true
        }
        persist()
    }

    private fun persist() {
        if (runsUnreadable) return
        store.save(PluginRunRecordCodec.encode(_runs.value), nextId)
    }

    private companion object {
        const val POLL_MS = 500L
    }
}

/**
 * The SharedPreferences codec for [PluginRuns]' records, kept pure so unit tests can reach
 * it without a Context. [decode] marks every record still `running` as
 * [PluginRunResult.Interrupted]: the processes behind them died with the last app process.
 */
internal object PluginRunRecordCodec {

    fun encode(runs: Map<String, PluginRun>): String {
        val array = JSONArray()
        runs.values.forEach { run ->
            val item = JSONObject()
                .put("id", run.id)
                .put("pluginId", run.pluginId)
                .put("contributionId", run.contributionId)
                .put("environmentId", run.environmentId)
                .put("kind", run.kind.wireName)
                .put("mode", if (run.mode == PluginRunMode.Session) "session" else "background")
                .put("startedAt", run.startedAt)
                .put("state", if (run.state is PluginRunState.Finished) "finished" else "running")
            run.title?.let { title ->
                val texts = JSONObject()
                title.texts.forEach { (language, text) -> texts.put(language, text) }
                item.put("title", texts)
            }
            run.sessionId?.let { item.put("sessionId", it) }
            when (val progress = run.progress) {
                PluginRunProgress.Unknown -> Unit
                PluginRunProgress.Indeterminate -> item.put("progressType", "indeterminate")
                is PluginRunProgress.Fraction -> item
                    .put("progressType", "fraction")
                    .put("progressValue", progress.value)
            }
            run.status?.let { item.put("status", it) }
            (run.state as? PluginRunState.Finished)?.let { state ->
                item.put("finishedAt", run.finishedAt ?: System.currentTimeMillis())
                item.put("result", encodeResult(state.result))
            }
            array.put(item)
        }
        return array.toString()
    }

    /** What the saved "plugin-runs" value decoded to. */
    sealed interface Decoded {
        /**
         * The stored records that could be read. Entries that failed to decode are
         * logged and skipped, so one corrupt record no longer takes the rest with it.
         */
        data class Loaded(val runs: Map<String, PluginRun>) : Decoded

        /**
         * The stored value is not a readable record array at all. It must be reported,
         * never answered with an empty map: the next save would write "[]" over it.
         */
        data object Unreadable : Decoded
    }

    /**
     * The saved runs; [Decoded.Unreadable] when the stored value is not a JSON array,
     * and per-record failures are logged through [log] and skipped. Every record still
     * `running` decodes as [PluginRunResult.Interrupted]: the processes behind them
     * died with the last app process.
     */
    fun decode(
        raw: String?,
        log: (tag: String, message: String, error: Throwable?) -> Unit = ::logcatWarning,
    ): Decoded {
        val array = try {
            JSONArray(raw ?: "[]")
        } catch (e: JSONException) {
            log(TAG, "plugin run records are not readable", e)
            return Decoded.Unreadable
        }
        val restored = mutableMapOf<String, PluginRun>()
        for (i in 0 until array.length()) {
            try {
                val item = array.getJSONObject(i)
                restored[item.getString("id")] = PluginRun(
                    id = item.getString("id"),
                    pluginId = item.getString("pluginId"),
                    contributionId = item.getString("contributionId"),
                    environmentId = item.getLong("environmentId"),
                    kind = PluginKind.entries.firstOrNull { it.wireName == item.getString("kind") }
                        ?: throw JSONException("unknown run kind"),
                    mode = if (item.optString("mode") == "session") PluginRunMode.Session else PluginRunMode.Background,
                    title = item.optJSONObject("title")?.let { texts ->
                        val map = mutableMapOf<String, String>()
                        texts.keys().forEach { language -> map[language] = texts.getString(language) }
                        LocalizedText(map)
                    },
                    sessionId = if (item.has("sessionId")) item.getLong("sessionId") else null,
                    startedAt = item.getLong("startedAt"),
                    progress = when (item.optString("progressType")) {
                        "indeterminate" -> PluginRunProgress.Indeterminate
                        "fraction" -> PluginRunProgress.Fraction(item.getDouble("progressValue"))
                        else -> PluginRunProgress.Unknown
                    },
                    status = item.optString("status").ifEmpty { null },
                    state = if (item.optString("state") == "finished") {
                        PluginRunState.Finished(decodeResult(item.optJSONObject("result")))
                    } else {
                        PluginRunState.Finished(PluginRunResult.Interrupted)
                    },
                    finishedAt = if (item.has("finishedAt")) item.getLong("finishedAt") else System.currentTimeMillis(),
                )
            } catch (e: JSONException) {
                log(TAG, "plugin run record $i is not readable", e)
            }
        }
        return Decoded.Loaded(restored)
    }

    private fun encodeResult(result: PluginRunResult): JSONObject = when (result) {
        is PluginRunResult.Succeeded -> JSONObject()
            .put("type", "succeeded")
            .put("message", result.message ?: JSONObject.NULL)
            .put("open", result.open ?: JSONObject.NULL)
        is PluginRunResult.Failed -> JSONObject()
            .put("type", "failed")
            .put("kind", result.kind?.name ?: JSONObject.NULL)
            .put("message", result.message ?: JSONObject.NULL)
            .put("open", result.open ?: JSONObject.NULL)
        PluginRunResult.Cancelled -> JSONObject().put("type", "cancelled")
        PluginRunResult.Interrupted -> JSONObject().put("type", "interrupted")
        is PluginRunResult.SessionEnded -> JSONObject()
            .put("type", "sessionEnded")
            .put("exitCode", result.exitCode ?: JSONObject.NULL)
    }

    private fun decodeResult(json: JSONObject?): PluginRunResult {
        fun text(key: String): String? =
            json?.takeIf { it.has(key) && !it.isNull(key) }?.optString(key)?.ifEmpty { null }
        return when (json?.optString("type")) {
            "succeeded" -> PluginRunResult.Succeeded(text("message"), text("open"))
            "failed" -> PluginRunResult.Failed(
                kind = text("kind")
                    ?.let { name -> ScriptFailureKind.entries.firstOrNull { it.name == name } },
                message = text("message"),
                open = text("open"),
            )
            "cancelled" -> PluginRunResult.Cancelled
            "sessionEnded" -> PluginRunResult.SessionEnded(
                if (json != null && json.has("exitCode") && !json.isNull("exitCode")) {
                    json.getInt("exitCode")
                } else {
                    null
                },
            )
            else -> PluginRunResult.Interrupted
        }
    }

    private const val TAG = "PluginRuns"
}

private const val RUNS_TAG = "PluginRuns"

/** The production [PluginRunRecordCodec.decode] log: a warning to logcat. */
private fun logcatWarning(tag: String, message: String, error: Throwable?) {
    if (error == null) Log.w(tag, message) else Log.w(tag, message, error)
}
