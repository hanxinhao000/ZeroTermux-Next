package io.zerotermux.next.plugins.data

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import io.zerotermux.next.plugins.PluginKind
import io.zerotermux.next.plugins.PluginRequest
import io.zerotermux.next.plugins.PluginResponse
import io.zerotermux.next.plugins.PluginScriptResult
import io.zerotermux.next.plugins.ScriptFailure
import io.zerotermux.next.plugins.ScriptFailureKind

/**
 * Encoding, limits and failure reporting of the plugin script protocol. Pure
 * functions over the types in `plugins/PluginScript.kt`; the process mechanics
 * live in [PluginScriptRunner].
 */
internal object PluginScriptProtocol {

    const val PROTOCOL_VERSION = 1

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

    /** The request as the single JSON object written to the script's standard input. */
    fun encodeRequest(request: PluginRequest): String {
        val environment = JSONObject()
            .put("id", request.environment.id)
            .put("distribution", request.environment.distribution.name.lowercase())
        val values = JSONObject()
        for ((key, value) in request.values) {
            values.put(key, JSONObject.wrap(value))
        }
        return JSONObject()
            .put("protocol", PROTOCOL_VERSION)
            .put("kind", request.kind.wireName)
            .put("environment", environment)
            .put("values", values)
            .toString()
    }

    /**
     * Decodes and validates a script's standard output. The envelope must be a
     * JSON object with a boolean "ok"; the payload fields must have their
     * protocol types when present (JSON null counts as absent), and unknown
     * fields are ignored.
     */
    fun decodeResponse(output: String): DecodedResponse {
        val text = output.trim()
        if (text.isEmpty()) return DecodedResponse.Invalid("empty output")
        return try {
            val json = JSONObject(text)
            val ok = json.opt("ok") as? Boolean ?: return DecodedResponse.MissingOk
            val response = PluginResponse(
                ok = ok,
                error = json.reqText("error"),
                text = json.reqText("text"),
                message = json.reqText("message"),
                values = json.reqValues("values"),
                items = json.reqItems("items"),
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
     * The sentence shown for a failed call: the response's own error when the
     * script sent one, else the last line of its standard error, else the
     * failure kind itself.
     */
    fun failureMessage(failure: ScriptFailure): String {
        failure.response?.error?.takeIf { it.isNotBlank() }?.let { return it }
        failure.stderrTail.lineSequence().lastOrNull { it.isNotBlank() }?.let { return it }
        failure.detail?.takeIf { it.isNotBlank() }?.let { return it }
        return when (failure.kind) {
            ScriptFailureKind.Timeout -> "the script timed out"
            ScriptFailureKind.OutputTooLarge -> "the script produced too much output"
            ScriptFailureKind.ExitCode ->
                failure.exitCode?.let { "the script exited with code $it" } ?: "the script failed"
            ScriptFailureKind.InvalidJson -> "the script's output was not a valid response"
            ScriptFailureKind.MissingOk -> "the script's response did not say whether it succeeded"
        }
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
