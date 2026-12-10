package dev.zerotermux.plugins.data

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import dev.zerotermux.plugins.PluginKind
import dev.zerotermux.plugins.PluginRequest
import dev.zerotermux.plugins.PluginResponse
import dev.zerotermux.plugins.PluginScriptResult
import dev.zerotermux.plugins.ScriptFailure
import dev.zerotermux.plugins.ScriptFailureKind
import dev.zerotermux.plugins.scriptWireName

/**
 * Encoding, limits and failure reporting of the plugin script protocol. Pure
 * functions over the types in `plugins/PluginScript.kt`; the process mechanics
 * live in [PluginScriptRunner].
 */
internal object PluginScriptProtocol {

    const val PROTOCOL_VERSION = 2

    /** Standard output cap for every call; the runner kills the script past it. */
    const val DEFAULT_MAX_OUTPUT = 256 * 1024

    /** How much of the script's standard error is kept for logs and the error fallback. */
    const val STDERR_TAIL_BYTES = 64 * 1024

    /** Grace period between `destroy()` and `destroyForcibly()` when a call times out. */
    const val KILL_GRACE_MS = 2_000L

    /**
     * The default timeout per call kind, in milliseconds. `runtime.*` and
     * `task.run` have no default: their callers decide, because creating or
     * stopping an environment and scheduled work have no meaningful bound.
     */
    fun defaultTimeoutMs(kind: PluginKind): Long? = when (kind) {
        PluginKind.Info -> 10_000L
        PluginKind.PanelLoad, PluginKind.PanelSubmit -> 30_000L
        PluginKind.Action -> 600_000L
        PluginKind.RuntimeCreate, PluginKind.RuntimeStart, PluginKind.RuntimeStop,
        PluginKind.RuntimeStatus, PluginKind.TaskRun -> null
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
            .toString()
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
                values = json.reqValues("values"),
                items = json.reqItems("items"),
                command = json.reqText("command"),
                state = json.reqText("state"),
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
        stdout: String,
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
        val decoded = decodeResponse(stdout)
        val responded = (decoded as? DecodedResponse.Response)?.response
        if (exitCode != 0) {
            return PluginScriptResult.Failed(
                ScriptFailure(
                    ScriptFailureKind.ExitCode,
                    exitCode = exitCode,
                    response = responded,
                    stderrTail = stderrTail,
                ),
            )
        }
        return when (decoded) {
            is DecodedResponse.Response -> PluginScriptResult.Responded(decoded.response)
            is DecodedResponse.Invalid -> PluginScriptResult.Failed(
                ScriptFailure(
                    ScriptFailureKind.InvalidJson,
                    stderrTail = stderrTail,
                    detail = decoded.detail,
                ),
            )
            DecodedResponse.MissingOk -> PluginScriptResult.Failed(
                ScriptFailure(ScriptFailureKind.MissingOk, stderrTail = stderrTail),
            )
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
        stdout: String,
        stderrTail: String,
    ): ScriptFailure = when (
        val result = interpret(
            exitCode = exitCode,
            timedOut = false,
            stdoutOverflowed = stdoutOverflowed,
            stdout = stdout,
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

    /**
     * The span of the first complete top-level JSON object in [text], as `start until end`.
     * Anything before the opening brace is ignored so a long-running script may log to
     * standard output before its response; null while the object is still incomplete.
     * Strings and escapes are honoured so braces inside them do not end the object early.
     */
    fun jsonObjectSpan(text: String): IntRange? {
        val start = text.indexOf('{')
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val c = text[i]
            when {
                inString -> when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
                c == '"' -> inString = true
                c == '{' -> depth++
                c == '}' -> {
                    depth--
                    if (depth == 0) return start until i + 1
                }
            }
        }
        return null
    }

    private fun JSONObject.reqText(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return get(key) as? String ?: throw BadResponseField(key)
    }

    private fun JSONObject.reqValues(key: String): Map<String, Any?>? {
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

/** The outcome of [PluginScriptProtocol.decodeResponse]. */
internal sealed interface DecodedResponse {
    data class Response(val response: PluginResponse) : DecodedResponse

    /** stdout was not a usable response; [detail] says why for logs and the error fallback. */
    data class Invalid(val detail: String) : DecodedResponse

    /** Valid JSON object without a boolean "ok". */
    data object MissingOk : DecodedResponse
}
