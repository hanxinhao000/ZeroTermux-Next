package dev.zerotermux.app

import android.content.Context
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
import dev.zerotermux.plugins.ScriptFailureKind
import dev.zerotermux.plugins.data.PluginDirs
import dev.zerotermux.plugins.data.PluginRunStore
import dev.zerotermux.plugins.data.PluginRuntime
import dev.zerotermux.plugins.data.PluginScriptProtocol
import dev.zerotermux.plugins.data.PluginScriptRunner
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
    /** Spawns (or returns the mock of) the session's transport; the real launch honors the pinned override. */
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
    ): PluginRunStart {
        val runId = "run-${nextId++}"
        store.save(PluginRunRecordCodec.encode(_runs.value), nextId)
        val request = runtime.pluginRequest(environment, profile, kind, values)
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
    ) = withContext(Dispatchers.IO) {
        runtime.scriptSpec(
            plugin, environment, profile, script,
            PluginScriptProtocol.environmentVariables(request), requestFile,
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
        val spec = specFor(plugin, environment, profile, script, request)
            ?: return PluginRunStart.Unsupported
        return try {
            val call = PluginScriptRunner.startBackground(
                spec, PluginScriptProtocol.encodeRequest(request),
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
                when (val result = call.await()) {
                    is BackgroundScriptResult.Responded -> {
                        // `ok: false` is still a response; it maps to a refusal, not a transport failure.
                        val response = result.response
                        val runResult = if (response.ok) {
                            PluginRunResult.Succeeded(response.message, response.open)
                        } else {
                            PluginRunResult.Failed(kind = null, message = response.error, open = response.open)
                        }
                        finish(runId) {
                            it.copy(
                                state = PluginRunState.Finished(runResult),
                                finishedAt = System.currentTimeMillis(),
                            )
                        }
                    }
                    is BackgroundScriptResult.Failed -> finish(runId) {
                        it.copy(
                            state = PluginRunState.Finished(
                                PluginRunResult.Failed(
                                    kind = result.failure.kind,
                                    message = result.failure.response?.error ?: result.failure.detail,
                                    open = result.failure.response?.open,
                                ),
                            ),
                            finishedAt = System.currentTimeMillis(),
                        )
                    }
                    BackgroundScriptResult.Cancelled -> finish(runId) {
                        it.copy(
                            state = PluginRunState.Finished(PluginRunResult.Cancelled),
                            finishedAt = System.currentTimeMillis(),
                        )
                    }
                }
            }
            PluginRunStart.Started(runId)
        } catch (e: IOException) {
            PluginRunStart.Failed(kind = null, message = null)
        } catch (e: RuntimeException) {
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
        val spec = specFor(plugin, environment, profile, script, request, requestFile = requestFile.name)
            ?: run {
                requestFile.delete()
                return PluginRunStart.Unsupported
            }
        val sessionTitle = title?.let { resolveTitle(it) }
        val sessionId = backend.newSession(environment.id, sessionTitle)
            ?: run {
                requestFile.delete()
                return PluginRunStart.Failed(kind = null, message = null)
            }
        sessions.setOverride(
            sessionId,
            SessionOverride(spec) { requestFile.delete() },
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
                    finish(runId) {
                        val result = if (runId in cancelled) {
                            PluginRunResult.Cancelled
                        } else {
                            PluginRunResult.SessionEnded(lastCode ?: record?.exitCode)
                        }
                        it.copy(
                            state = PluginRunState.Finished(result),
                            finishedAt = System.currentTimeMillis(),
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
        _runs.value = PluginRunRecordCodec.decode(store.loadRuns())
        persist()
    }

    private fun persist() {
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

    /** The saved runs; corrupt or missing data decodes to an empty registry. */
    fun decode(raw: String?): Map<String, PluginRun> {
        val restored = mutableMapOf<String, PluginRun>()
        runCatching {
            val array = JSONArray(raw ?: "[]")
            for (i in 0 until array.length()) {
                val item = array.getJSONObject(i)
                restored[item.getString("id")] = PluginRun(
                    id = item.getString("id"),
                    pluginId = item.getString("pluginId"),
                    contributionId = item.getString("contributionId"),
                    environmentId = item.getLong("environmentId"),
                    kind = PluginKind.entries.first { it.wireName == item.getString("kind") },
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
            }
        }
        return restored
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
}
