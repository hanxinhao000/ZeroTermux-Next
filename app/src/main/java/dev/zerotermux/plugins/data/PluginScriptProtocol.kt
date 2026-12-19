package dev.zerotermux.plugins.data

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import dev.zerotermux.environment.DirectoryBind
import dev.zerotermux.plugins.PluginEnvironmentChange
import dev.zerotermux.plugins.PluginKind
import dev.zerotermux.plugins.PluginNewProfile
import dev.zerotermux.plugins.PluginRequest
import dev.zerotermux.plugins.PluginResponse
import dev.zerotermux.plugins.PluginScriptEvent
import dev.zerotermux.plugins.PluginScriptResult
import dev.zerotermux.plugins.PluginSessionContext
import dev.zerotermux.plugins.PluginTerminalApply
import dev.zerotermux.plugins.PluginTerminalColors
import dev.zerotermux.plugins.PluginTerminalContext
import dev.zerotermux.plugins.PluginTerminalStatusLine
import dev.zerotermux.plugins.PluginUiUpdate
import dev.zerotermux.plugins.ScriptFailure
import dev.zerotermux.plugins.ScriptFailureKind
import dev.zerotermux.plugins.TERMINAL_FONT_SIZES
import dev.zerotermux.plugins.scriptWireName

/**
 * Encoding, limits, event-stream decoding and failure reporting of the plugin script
 * protocol. Pure functions and the line decoder over the types in
 * `plugins/PluginScript.kt`; the process mechanics live in [PluginScriptRunner].
 */
internal object PluginScriptProtocol {

    const val PROTOCOL_VERSION = 2

    /** Standard output cap for every call; the runner kills the script past it. */
    const val DEFAULT_MAX_OUTPUT = 256 * 1024

    /** How much of the script's standard error is kept for logs and the error fallback. */
    const val STDERR_TAIL_BYTES = 64 * 1024

    /** Grace period between `destroy()` and `destroyForcibly()` when a call times out. */
    const val KILL_GRACE_MS = 2_000L

    /** Grace period between SIGTERM and SIGKILL when a person cancels a background run. */
    const val CANCEL_GRACE_MS = 10_000L

    /**
     * The default timeout per call kind, in milliseconds. Calls a person triggers run in the
     * background registry or a session and have no default at all; `runtime.*` and `task.run`
     * likewise have none because their callers decide.
     */
    fun defaultTimeoutMs(kind: PluginKind): Long? = when (kind) {
        PluginKind.Info,
        PluginKind.HookEnvironmentCreated,
        PluginKind.HookEnvironmentBeforeStart,
        PluginKind.HookEnvironmentStarted,
        PluginKind.HookEnvironmentBeforeStop,
        PluginKind.HookSessionOpened -> 10_000L
        PluginKind.PanelLoad, PluginKind.UiLoad, PluginKind.DataLoad -> 30_000L
        PluginKind.Action, PluginKind.PanelSubmit,
        PluginKind.RuntimeCreate, PluginKind.RuntimeStart, PluginKind.RuntimeStop,
        PluginKind.RuntimeStatus, PluginKind.TaskRun,
        PluginKind.ServiceStart, PluginKind.ServiceStop,
        PluginKind.UiEvent, PluginKind.McpCall,
        PluginKind.TerminalStatus, PluginKind.Call -> null
    }

    /**
     * The request as the single JSON object written to the script's standard input
     * (doc/plugins.md, script protocol): `environment` carries the environment id, its
     * os-release identity, the runtime engine and whether scripts run as uid 0.
     */
    fun encodeRequest(request: PluginRequest): String {
        val environment = JSONObject()
            .put("id", request.environment.id)
            .put(
                "os",
                JSONObject()
                    .put("id", request.environment.os.id)
                    .put("idLike", JSONArray(request.environment.os.idLike))
                    .put("versionId", request.environment.os.versionId ?: JSONObject.NULL),
            )
            .put("runtime", request.environment.runtime.scriptWireName)
            .put("root", request.environment.root)
        val values = JSONObject()
        for ((key, value) in request.values) {
            values.put(key, JSONObject.wrap(value))
        }
        return JSONObject()
            .put("protocol", PROTOCOL_VERSION)
            .put("kind", request.kind.wireName)
            .put("locale", request.locale)
            .put("environment", environment)
            .put("values", values)
            .put("terminal", request.terminal?.let { terminalContextJson(it) } ?: JSONObject.NULL)
            .put("session", request.session?.let { sessionContextJson(it) } ?: JSONObject.NULL)
            .toString()
    }

    /**
     * The request's "terminal": the settings in effect when the call was triggered,
     * in the same shape the plugin data files use — `colorScheme` is a `colorSchemes`
     * file's content, `extraKeys` the rows of an `extraKeys` file.
     */
    private fun terminalContextJson(context: PluginTerminalContext): JSONObject = JSONObject()
        .put("colorScheme", colorSchemeJson(context.colorScheme))
        .put("extraKeys", keyRowsJson(context.extraKeys))
        .put("fontSize", context.fontSize)
        .apply {
            context.cursorBlink?.let { put("cursorBlink", it) }
            context.scrollbackLines?.let { put("scrollbackLines", it) }
            context.bellVibrate?.let { put("bellVibrate", it) }
        }

    private fun colorSchemeJson(colors: PluginTerminalColors): JSONObject {
        val scheme = JSONObject()
            .put("foreground", colorHex(colors.foreground))
            .put("background", colorHex(colors.background))
            .put("ansi", JSONArray(colors.ansi.map { colorHex(it) }))
        colors.cursor?.let { scheme.put("cursor", colorHex(it)) }
        return scheme
    }

    /** "#RRGGBB" when fully opaque, "#AARRGGBB" otherwise — the colorSchemes file format. */
    private fun colorHex(argb: Int): String =
        if (argb ushr 24 == 0xFF) "#%06X".format(argb and 0xFFFFFF) else "#%08X".format(argb)

    private fun keyRowsJson(rows: List<List<String>>): JSONArray =
        JSONArray(rows.map { row -> JSONArray(row) })

    /** The request's "session": the terminal session that triggered the call, if any. */
    private fun sessionContextJson(context: PluginSessionContext): JSONObject = JSONObject()
        .put("title", context.title ?: JSONObject.NULL)
        .put("environmentId", context.environmentId)

    /** Encodes a [PluginResponse] back into JSON for debug run records. */
    fun encodeResponse(response: PluginResponse): String {
        val obj = JSONObject().put("ok", response.ok)
        response.error?.let { obj.put("error", it) }
        response.text?.let { obj.put("text", it) }
        response.message?.let { obj.put("message", it) }
        response.values?.let { obj.put("values", JSONObject.wrap(it)) }
        response.items?.let { obj.put("items", JSONObject.wrap(it)) }
        response.options?.let { obj.put("options", JSONObject.wrap(it)) }
        response.command?.let { obj.put("command", it) }
        response.state?.let { obj.put("state", it) }
        response.open?.let { obj.put("open", it) }
        response.page?.let { obj.put("page", it) }
        response.close?.let { obj.put("close", it) }
        response.content?.let { obj.put("content", JSONObject.wrap(it)) }
        response.data?.let { obj.put("data", JSONObject.wrap(it)) }
        response.checked?.let { obj.put("checked", it) }
        return obj.toString()
    }

    /**
     * Decodes one `{"status": ..., "action": ...}` line emitted by a resident
     * `terminalStatus` script, or null when the line is not a valid status update.
     */
    fun decodeTerminalStatus(line: String): PluginTerminalStatusLine? {
        val obj = when (val parsed = parseJsonDocument(line)) {
            is JsonDocument.Parsed -> parsed.value as? JSONObject ?: return null
            is JsonDocument.Invalid -> return null
        }
        val status = obj.opt("status") as? String ?: return null
        val action = when (val raw = obj.opt("action")) {
            null, JSONObject.NULL -> null
            is String -> raw.takeIf { it.isNotEmpty() }
            else -> return null
        }
        return PluginTerminalStatusLine(status = status, action = action)
    }

    /**
     * Folds the script's standard output — one JSON object per line — into the call's
     * outcome. The first line carrying `ok` is the final response and must be the last
     * line; every other line is an event handed to [onEvent]. With [eventsAfterResponse]
     * (persistent calls) lines after the response keep arriving as events instead of
     * failing the call. The first malformed line makes the whole output invalid.
     */
    internal class StreamDecoder(private val eventsAfterResponse: Boolean = false) {
        /**
         * The decoded final response; null until the `ok` line arrives and validates.
         * [feed] runs on the runner's pipe-reader thread while callers poll [responded]
         * on their own, so the fields are volatile: [responded] must never turn true
         * before the payload it stands for is visible.
         */
        @Volatile var response: PluginResponse? = null
            private set

        /** Why the output was rejected, when a line could not be used. */
        @Volatile var invalid: String? = null
            private set

        /**
         * The stream has its answer: an `ok` line arrived, or a malformed line already
         * doomed it. Persistent callers stop waiting on this.
         */
        val responded: Boolean get() = response != null || invalid != null

        /**
         * Folds one output line into the call. [onUi] gets `{"ui": ...}` page updates;
         * [onEvent] — kept last so the common `feed(line) { ... }` idiom still means
         * events — gets the progress/status/open lines.
         */
        fun feed(
            line: String,
            onUi: (PluginUiUpdate) -> Unit = {},
            onEvent: (PluginScriptEvent) -> Unit = {},
        ) {
            if (invalid != null || line.isBlank()) return
            if (response != null) {
                if (eventsAfterResponse) {
                    // A persistent script keeps writing after its answer; only event-shaped
                    // objects reach the caller, everything else is ignored like log noise.
                    val document = parseJsonDocument(line)
                    val json = (document as? JsonDocument.Parsed)?.value
                    if (json is JSONObject && !json.has("ok")) {
                        if (json.has("ui")) decodeUiUpdate(json)?.let(onUi)
                        else decodeEvent(json)?.let(onEvent)
                    }
                } else {
                    invalid = "data after the final response"
                }
                return
            }
            when (val decoded = decodeLine(line)) {
                is ScriptLine.Invalid -> invalid = decoded.detail
                is ScriptLine.Response -> when (val result = decodeResponse(decoded.text)) {
                    is DecodedResponse.Response -> response = result.response
                    is DecodedResponse.Invalid -> invalid = result.detail
                    DecodedResponse.MissingOk -> invalid = "response has no boolean ok"
                }
                is ScriptLine.Event -> onEvent(decoded.event)
                is ScriptLine.Ui -> onUi(decoded.update)
                ScriptLine.Ignored -> Unit
            }
        }
    }

    /** What one output line turned out to be. */
    private sealed interface ScriptLine {
        /** A line carrying `ok`; [text] is the raw line for [decodeResponse]. */
        data class Response(val text: String) : ScriptLine
        data class Event(val event: PluginScriptEvent) : ScriptLine

        /** A `{"ui": ...}` line: a plugin page update pushed while a call is open. */
        data class Ui(val update: PluginUiUpdate) : ScriptLine

        /** Valid JSON that is neither a response nor a known event; future kinds may use it. */
        data object Ignored : ScriptLine
        data class Invalid(val detail: String) : ScriptLine
    }

    private fun decodeLine(line: String): ScriptLine {
        val document = parseJsonDocument(line)
        if (document is JsonDocument.Invalid) return ScriptLine.Invalid(document.detail)
        val json = (document as JsonDocument.Parsed).value
        if (json !is JSONObject) return ScriptLine.Invalid("not a JSON object")
        return when {
            json.has("ok") -> ScriptLine.Response(line)
            json.has("ui") -> decodeUiUpdate(json)?.let { ScriptLine.Ui(it) } ?: ScriptLine.Ignored
            else -> decodeEvent(json)?.let { ScriptLine.Event(it) } ?: ScriptLine.Ignored
        }
    }

    /**
     * The page update a `{"ui": ...}` line carries, or null when the object is malformed —
     * a bad update is ignored like any unknown line rather than failing the call, since
     * the script's response may already be on its way.
     */
    private fun decodeUiUpdate(json: JSONObject): PluginUiUpdate? {
        val ui = json.opt("ui") as? JSONObject ?: return null
        return (decodeUiFields(ui) as? DecodedUiUpdate.Update)?.update
    }

    /**
     * The page update an object of `ui` fields carries: the payload of a protocol 2 `{"ui": ...}`
     * line and the params of a protocol 3 `ui/update` without its `view`. Types follow the
     * `ui.*` response fields; [DecodedUiUpdate.Invalid] names the member that does not.
     */
    fun decodeUiFields(ui: JSONObject): DecodedUiUpdate = try {
        DecodedUiUpdate.Update(
            PluginUiUpdate(
                values = ui.reqMap("values"),
                items = ui.reqItems("items"),
                options = ui.reqMap("options"),
                page = ui.reqText("page"),
                close = ui.reqBool("close"),
                apply = ui.reqApply("apply"),
                environment = ui.reqEnvironment("environment"),
                message = ui.reqText("message"),
            ),
        )
    } catch (e: JSONException) {
        DecodedUiUpdate.Invalid("")
    } catch (e: BadResponseField) {
        DecodedUiUpdate.Invalid(e.key)
    } catch (e: StackOverflowError) {
        DecodedUiUpdate.Invalid("")
    }

    /**
     * The event a non-response line carries, or null when it is a JSON object the protocol
     * does not define an event for. A malformed event value (a `progress` outside 0–1, a
     * non-string `status`) is ignored like any unknown object rather than failing the call.
     */
    private fun decodeEvent(json: JSONObject): PluginScriptEvent? = when {
        json.has("progress") -> when {
            json.isNull("progress") -> PluginScriptEvent.Progress(null)
            json.opt("progress") is Number ->
                (json.opt("progress") as Number).toDouble()
                    .takeIf { it in 0.0..1.0 }
                    ?.let { PluginScriptEvent.Progress(it) }
            else -> null
        }
        json.has("status") -> (json.opt("status") as? String)?.let { PluginScriptEvent.Status(it) }
        json.has("open") -> (json.opt("open") as? String)?.let { PluginScriptEvent.Open(it) }
        else -> null
    }

    /**
     * The `ZT_*` environment a script call carries into the environment, mirroring the
     * request so scripts never have to parse the JSON for the common facts: identity,
     * locale, os-release, runtime, root, and each top-level scalar `values` entry as
     * `ZT_VALUE_<key>` (keys outside [VALUE_KEY] set no variable).
     */
    fun environmentVariables(request: PluginRequest): Map<String, String> {
        val environment = request.environment
        val variables = linkedMapOf(
            "ZT_PROTOCOL" to PROTOCOL_VERSION.toString(),
            "ZT_KIND" to request.kind.wireName,
            "ZT_LOCALE" to request.locale,
            "ZT_ENV_ID" to environment.id.toString(),
            "ZT_OS_ID" to environment.os.id,
            "ZT_OS_ID_LIKE" to environment.os.idLike.joinToString(" "),
            "ZT_OS_VERSION_ID" to (environment.os.versionId ?: ""),
            "ZT_RUNTIME" to environment.runtime.scriptWireName,
            "ZT_ROOT" to if (environment.root) "1" else "0",
            // The terminal/session context as flat scalars; structured parts stay JSON-only.
            "ZT_TERMINAL_FONT_SIZE" to (request.terminal?.fontSize?.toString() ?: ""),
            "ZT_TERMINAL_CURSOR_BLINK" to when (request.terminal?.cursorBlink) {
                true -> "1"
                false -> "0"
                null -> ""
            },
            "ZT_TERMINAL_SCROLLBACK_LINES" to (request.terminal?.scrollbackLines?.toString() ?: ""),
            "ZT_TERMINAL_BELL_VIBRATE" to when (request.terminal?.bellVibrate) {
                true -> "1"
                false -> "0"
                null -> ""
            },
            "ZT_SESSION" to if (request.session != null) "1" else "0",
            "ZT_SESSION_TITLE" to (request.session?.title ?: ""),
            "ZT_SESSION_ENV_ID" to (request.session?.environmentId?.toString() ?: ""),
        )
        for ((key, value) in request.values) {
            if (!VALUE_KEY.matches(key)) continue
            val text = when (value) {
                is String -> value
                is Boolean, is Number -> value.toString()
                else -> continue
            }
            variables["ZT_VALUE_$key"] = text
        }
        return variables
    }

    /** A `values` key usable as the tail of a `ZT_VALUE_` variable name. */
    private val VALUE_KEY = Regex("[A-Za-z0-9_]+")

    /**
     * Decodes and validates a script's standard output. The envelope must be a
     * JSON object with a boolean "ok"; the payload fields must have their
     * protocol types when present (JSON null counts as absent), and unknown
     * fields are ignored.
     */
    fun decodeResponse(output: String): DecodedResponse {
        val text = output.trim()
        if (text.isEmpty()) return DecodedResponse.Invalid("empty output")
        val document = parseJsonDocument(text)
        if (document is JsonDocument.Invalid) return DecodedResponse.Invalid(document.detail)
        val json = (document as JsonDocument.Parsed).value as? JSONObject
            ?: return DecodedResponse.Invalid("not a JSON object")
        return try {
            val ok = json.opt("ok") as? Boolean ?: return DecodedResponse.MissingOk
            val response = PluginResponse(
                ok = ok,
                error = json.reqText("error"),
                text = json.reqText("text"),
                message = json.reqText("message"),
                values = json.reqMap("values"),
                items = json.reqItems("items"),
                options = json.reqMap("options"),
                command = json.reqText("command"),
                state = json.reqText("state"),
                open = json.reqText("open"),
                apply = json.reqApply("apply"),
                environment = json.reqEnvironment("environment"),
                page = json.reqText("page"),
                close = json.reqBool("close"),
                content = json.reqContent("content"),
                data = json.reqData("data"),
                checked = json.reqBool("checked"),
            )
            DecodedResponse.Response(response)
        } catch (e: JSONException) {
            DecodedResponse.Invalid(e.message ?: "malformed JSON")
        } catch (e: BadResponseField) {
            DecodedResponse.Invalid("field '${e.key}' has the wrong type")
        } catch (e: StackOverflowError) {
            // org.json parses recursively; a hostile script could nest deep enough
            // to overflow the stack, so depth is rejected like any bad response.
            DecodedResponse.Invalid("JSON nested too deeply")
        }
    }

    /**
     * Maps a finished process to the call's result. A timed-out or over-limit
     * call fails regardless of exit status; otherwise a non-zero exit fails
     * even when the script printed a valid response, which is kept on the
     * failure for its error field.
     */
    fun interpret(
        exitCode: Int,
        timedOut: Boolean,
        stdoutOverflowed: Boolean,
        decoder: StreamDecoder,
        stderrTail: String,
    ): PluginScriptResult {
        if (timedOut) {
            return PluginScriptResult.Failed(
                ScriptFailure(ScriptFailureKind.Timeout, stderrTail = stderrTail),
            )
        }
        if (stdoutOverflowed) {
            return PluginScriptResult.Failed(
                ScriptFailure(ScriptFailureKind.OutputTooLarge, stderrTail = stderrTail),
            )
        }
        if (exitCode != 0) {
            return PluginScriptResult.Failed(
                ScriptFailure(
                    ScriptFailureKind.ExitCode,
                    exitCode = exitCode,
                    response = decoder.response,
                    stderrTail = stderrTail,
                ),
            )
        }
        return when {
            decoder.invalid != null -> PluginScriptResult.Failed(
                ScriptFailure(
                    ScriptFailureKind.InvalidJson,
                    stderrTail = stderrTail,
                    detail = decoder.invalid,
                ),
            )
            decoder.response == null -> PluginScriptResult.Failed(
                ScriptFailure(ScriptFailureKind.MissingOk, stderrTail = stderrTail),
            )
            else -> PluginScriptResult.Responded(decoder.response!!)
        }
    }

    /**
     * Maps a persistent call whose process died before answering to its failure. The
     * caller only invokes this once the process is known dead, so [exitCode] is the
     * real status. A valid answer the process still exited after is an
     * [ScriptFailureKind.EarlyExit], not bad JSON: the supervisor quit instead of
     * staying up, and its answer stays on the failure for its own error text.
     */
    fun exitedEarlyFailure(
        exitCode: Int,
        stdoutOverflowed: Boolean,
        decoder: StreamDecoder,
        stderrTail: String,
    ): ScriptFailure = when (
        val result = interpret(
            exitCode = exitCode,
            timedOut = false,
            stdoutOverflowed = stdoutOverflowed,
            decoder = decoder,
            stderrTail = stderrTail,
        )
    ) {
        is PluginScriptResult.Failed -> result.failure
        is PluginScriptResult.Responded -> ScriptFailure(
            ScriptFailureKind.EarlyExit,
            exitCode = exitCode,
            response = result.response,
            stderrTail = stderrTail,
        )
    }

    private fun JSONObject.reqBool(key: String): Boolean? {
        if (!has(key) || isNull(key)) return null
        return get(key) as? Boolean ?: throw BadResponseField(key)
    }

    private fun JSONObject.reqApply(key: String): PluginTerminalApply? {
        if (!has(key) || isNull(key)) return null
        val value = get(key)
        if (value !is JSONObject) throw BadResponseField(key)
        val apply = PluginTerminalApply(
            colorScheme = value.reqColorScheme(),
            extraKeys = value.reqKeyLayout(),
            fontSize = value.reqFontSize(),
        )
        // An empty apply object is not a change; treat it like an absent field.
        return apply.takeUnless { it.isEmpty }
    }

    private fun JSONObject.reqColorScheme(): PluginTerminalColors? {
        if (!has("colorScheme") || isNull("colorScheme")) return null
        val value = get("colorScheme")
        if (value !is JSONObject) throw BadResponseField("apply.colorScheme")
        // The colorSchemes data-file format, parsed by the same parser the files use.
        return PluginDataFiles.parseColorScheme(value.toString())
            ?: throw BadResponseField("apply.colorScheme")
    }

    private fun JSONObject.reqKeyLayout(): List<List<String>>? {
        if (!has("extraKeys") || isNull("extraKeys")) return null
        val value = get("extraKeys")
        if (value !is JSONObject && value !is JSONArray) throw BadResponseField("apply.extraKeys")
        // The extraKeys data-file format: {"rows":[[...]]} or a bare array of rows.
        return PluginDataFiles.parseKeyLayout(value.toString())
            ?: throw BadResponseField("apply.extraKeys")
    }

    private fun JSONObject.reqFontSize(): Int? {
        if (!has("fontSize") || isNull("fontSize")) return null
        val value = get("fontSize")
        // Only integer JSON numbers; "13.0" and "13px" are not sizes.
        if (value !is Int && value !is Long) throw BadResponseField("apply.fontSize")
        val size = (value as Number).toInt()
        if (size !in TERMINAL_FONT_SIZES) throw BadResponseField("apply.fontSize")
        return size
    }

    private fun JSONObject.reqEnvironment(key: String): PluginEnvironmentChange? {
        if (!has(key) || isNull(key)) return null
        val value = get(key)
        if (value !is JSONObject) throw BadResponseField(key)
        val profile = value.reqText("profile")
        val newProfile = value.reqNewProfile()
        if (profile != null && newProfile != null) throw BadResponseField(key)
        val change = PluginEnvironmentChange(
            name = value.reqText("name"),
            profile = profile,
            newProfile = newProfile,
            loginShell = value.reqText("loginShell"),
        )
        return change.takeUnless { it.isEmpty }
    }

    /**
     * `environment.newProfile`: a runtime profile spec in the profile store's JSON shape.
     * Limits are checked here the way the profile editor checks them — memory a
     * positive number of MB, CPU a share of 1 to 100 percent.
     */
    private fun JSONObject.reqNewProfile(): PluginNewProfile? {
        if (!has("newProfile") || isNull("newProfile")) return null
        val value = get("newProfile")
        if (value !is JSONObject) throw BadResponseField("environment.newProfile")
        return PluginNewProfile(
            sharedStorage = value.reqBool("sharedStorage"),
            binds = value.reqBinds(),
            dns = value.reqDns(),
            fakeRoot = value.reqBool("fakeRoot"),
            isolate = value.reqBool("isolate"),
            memoryLimitMb = value.reqLimit("memoryLimitMb"),
            cpuLimitPercent = value.reqLimit("cpuLimitPercent", 1..100),
            hostname = value.reqText("hostname"),
            readOnlyRoot = value.reqBool("readOnlyRoot"),
        )
    }

    private fun JSONObject.reqBinds(): List<DirectoryBind>? {
        if (!has("binds") || isNull("binds")) return null
        val value = get("binds")
        if (value !is JSONArray) throw BadResponseField("environment.newProfile.binds")
        return (0 until value.length()).map { index ->
            val bind = value.get(index)
            if (bind !is JSONObject) throw BadResponseField("environment.newProfile.binds")
            val host = bind.reqText("host")
            val guest = bind.reqText("guest")
            if (host.isNullOrBlank() || guest.isNullOrBlank()) {
                throw BadResponseField("environment.newProfile.binds")
            }
            DirectoryBind(host, guest, bind.reqBool("readOnly") ?: false)
        }
    }

    private fun JSONObject.reqDns(): List<String>? {
        if (!has("dns") || isNull("dns")) return null
        val value = get("dns")
        if (value !is JSONArray) throw BadResponseField("environment.newProfile.dns")
        return (0 until value.length()).map { index ->
            val server = value.get(index)
            if (server !is String || server.isBlank()) {
                throw BadResponseField("environment.newProfile.dns")
            }
            server
        }
    }

    private fun JSONObject.reqLimit(key: String, range: IntRange? = null): Int? {
        if (!has(key) || isNull(key)) return null
        val value = get(key)
        if (value !is Int && value !is Long) throw BadResponseField(key)
        val number = (value as Number).toInt()
        if (number <= 0 || (range != null && number !in range)) throw BadResponseField(key)
        return number
    }

    /**
     * `mcp.call`'s `content`: any JSON value — the tool result may be text or a
     * structured object or array, so nothing beyond JSON is rejected here.
     */
    private fun JSONObject.reqContent(key: String): Any? {
        if (!has(key) || isNull(key)) return null
        return jsonToKotlin(get(key))
    }

    /**
     * `data.load`'s `data`: the generated data file's content. The file formats are
     * objects or arrays (a color scheme, a rows object or bare rows), so anything
     * else is a malformed answer rather than a value to pass through.
     */
    private fun JSONObject.reqData(key: String): Any? {
        if (!has(key) || isNull(key)) return null
        val value = get(key)
        if (value !is JSONObject && value !is JSONArray) throw BadResponseField(key)
        return jsonToKotlin(value)
    }

    private fun JSONObject.reqText(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return get(key) as? String ?: throw BadResponseField(key)
    }

    private fun JSONObject.reqMap(key: String): Map<String, Any?>? {
        if (!has(key) || isNull(key)) return null
        val value = get(key)
        if (value !is JSONObject) throw BadResponseField(key)
        return value.toKotlinMap()
    }

    private fun JSONObject.reqItems(key: String): List<Any?>? {
        if (!has(key) || isNull(key)) return null
        val value = get(key)
        if (value !is JSONArray) throw BadResponseField(key)
        return (0 until value.length()).map { jsonToKotlin(value.get(it)) }
    }

    private fun JSONObject.toKotlinMap(): Map<String, Any?> {
        val map = LinkedHashMap<String, Any?>()
        val keys = keys()
        while (keys.hasNext()) {
            val key = keys.next()
            map[key] = jsonToKotlin(get(key))
        }
        return map
    }

    private fun jsonToKotlin(value: Any?): Any? = when (value) {
        null, JSONObject.NULL -> null
        is JSONObject -> value.toKotlinMap()
        is JSONArray -> (0 until value.length()).map { jsonToKotlin(value.get(it)) }
        else -> value
    }

    private class BadResponseField(val key: String) : Exception(key)
}

/** The outcome of [PluginScriptProtocol.decodeUiFields]. */
internal sealed interface DecodedUiUpdate {
    data class Update(val update: PluginUiUpdate) : DecodedUiUpdate

    /** The member named by [key] (empty when the whole object is unusable) has the wrong type. */
    data class Invalid(val key: String) : DecodedUiUpdate
}

/** The outcome of [PluginScriptProtocol.decodeResponse]. */
internal sealed interface DecodedResponse {
    data class Response(val response: PluginResponse) : DecodedResponse

    /** stdout was not a usable response; [detail] says why for logs and the error fallback. */
    data class Invalid(val detail: String) : DecodedResponse

    /** Valid JSON object without a boolean "ok". */
    data object MissingOk : DecodedResponse
}
