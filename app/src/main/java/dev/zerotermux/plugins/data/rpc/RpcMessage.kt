package dev.zerotermux.plugins.data.rpc

import dev.zerotermux.plugins.data.JsonDocument
import dev.zerotermux.plugins.data.parseJsonDocument
import org.json.JSONArray
import org.json.JSONObject

/** The protocol 3 error codes (doc: protocol 3, error codes). */
internal object RpcCodes {
    const val PARSE_ERROR = -32700
    const val INVALID_REQUEST = -32600
    const val METHOD_NOT_FOUND = -32601
    const val INVALID_PARAMS = -32602
    const val INTERNAL_ERROR = -32603
    const val REQUEST_CANCELLED = -32800
    const val BUSY = -32006
    const val INVALID_STATE = -32008
    const val TIMEOUT = -32009
    const val CHAIN_CANCELLED = -32011
    const val CHAIN_FAILED = -32012
    const val PLUGIN_FAILED = -32050
}

internal data class RpcError(val code: Int, val message: String, val data: JSONObject? = null)

/**
 * One decoded line. Ids are [Long] or [String]; a request id the peer chose may be either,
 * ours are always positive longs.
 */
internal sealed interface RpcMessage {
    data class Request(val id: Any, val method: String, val params: JSONObject) : RpcMessage
    data class Notification(val method: String, val params: JSONObject) : RpcMessage
    data class Success(val id: Any, val result: Any?) : RpcMessage
    data class Failure(val id: Any?, val error: RpcError) : RpcMessage
}

internal sealed interface RpcDecoded {
    data class Message(val message: RpcMessage) : RpcDecoded

    /** Not a valid message; [id] is what could be read of it, [code] the error to answer with. */
    data class Invalid(val id: Any?, val code: Int, val detail: String) : RpcDecoded
}

/**
 * Protocol 3 line codec. It shares nothing with the protocol 2 decoder on purpose: the two
 * protocols are chosen by manifest schema and never guessed from output.
 */
internal object RpcCodec {

    fun decode(line: String): RpcDecoded {
        val first = line.trimStart().firstOrNull()
        if (first != '{' && first != '[') return RpcDecoded.Invalid(null, RpcCodes.PARSE_ERROR, "not a JSON object")
        val root = when (val doc = parseJsonDocument(line)) {
            is JsonDocument.Invalid -> return RpcDecoded.Invalid(null, RpcCodes.PARSE_ERROR, doc.detail)
            is JsonDocument.Parsed -> doc.value
        }
        if (root !is JSONObject) {
            return RpcDecoded.Invalid(null, RpcCodes.INVALID_REQUEST, "not an object (batches are not supported)")
        }
        val hasId = root.has("id")
        // An error answering an unreadable line carries a null id; nothing else may.
        val nullId = hasId && root.isNull("id") && !root.has("method") && root.has("error")
        val id: Any? = if (hasId) normalizeId(root.opt("id")) else null
        if (hasId && id == null && !nullId) return RpcDecoded.Invalid(null, RpcCodes.INVALID_REQUEST, "invalid id")
        if (root.opt("jsonrpc") != "2.0") {
            return RpcDecoded.Invalid(id, RpcCodes.INVALID_REQUEST, "jsonrpc must be \"2.0\"")
        }
        val method = root.opt("method")
        if (method != null) {
            if (method !is String || method.isEmpty()) {
                return RpcDecoded.Invalid(id, RpcCodes.INVALID_REQUEST, "invalid method")
            }
            val params = when (val raw = if (root.has("params")) root.opt("params") else JSONObject()) {
                is JSONObject -> raw
                else -> return RpcDecoded.Invalid(id, RpcCodes.INVALID_PARAMS, "params must be an object")
            }
            return RpcDecoded.Message(
                if (id == null) RpcMessage.Notification(method, params) else RpcMessage.Request(id, method, params),
            )
        }
        val error = root.opt("error")
        if (error != null) {
            if (error !is JSONObject) return RpcDecoded.Invalid(id, RpcCodes.INVALID_REQUEST, "invalid error")
            val code = (error.opt("code") as? Number)?.takeIf { it.toDouble() == it.toLong().toDouble() }?.toInt()
                ?: return RpcDecoded.Invalid(id, RpcCodes.INVALID_REQUEST, "invalid error code")
            val message = error.opt("message") as? String ?: ""
            return RpcDecoded.Message(RpcMessage.Failure(id, RpcError(code, message, error.optJSONObject("data"))))
        }
        if (root.has("result")) {
            if (id == null) return RpcDecoded.Invalid(null, RpcCodes.INVALID_REQUEST, "response without id")
            return RpcDecoded.Message(RpcMessage.Success(id, root.opt("result")))
        }
        return RpcDecoded.Invalid(id, RpcCodes.INVALID_REQUEST, "neither method, result nor error")
    }

    /** A string, or an integral number; null (JSON null, booleans, fractions) is not an id. */
    private fun normalizeId(raw: Any?): Any? = when (raw) {
        is String -> raw
        is Int -> raw.toLong()
        is Long -> raw
        else -> null
    }

    /**
     * The line for [message], top-level members in the fixed order shell tools rely on:
     * jsonrpc, id, method, params for requests; jsonrpc, id, result or error for responses.
     * org.json does not keep key order everywhere, so the envelope is written by hand.
     */
    fun encode(message: RpcMessage): String = buildString {
        append("{\"jsonrpc\":\"2.0\"")
        when (message) {
            is RpcMessage.Request -> {
                append(",\"id\":").append(idText(message.id))
                append(",\"method\":").append(JSONObject.quote(message.method))
                append(",\"params\":").append(message.params.toString())
            }
            is RpcMessage.Notification -> {
                append(",\"method\":").append(JSONObject.quote(message.method))
                append(",\"params\":").append(message.params.toString())
            }
            is RpcMessage.Success -> {
                append(",\"id\":").append(idText(message.id))
                append(",\"result\":").append(valueText(message.result))
            }
            is RpcMessage.Failure -> {
                append(",\"id\":").append(message.id?.let(::idText) ?: "null")
                val error = JSONObject().put("code", message.error.code).put("message", message.error.message)
                message.error.data?.let { error.put("data", it) }
                append(",\"error\":").append(error.toString())
            }
        }
        append('}')
    }

    private fun idText(id: Any): String = if (id is String) JSONObject.quote(id) else id.toString()

    private fun valueText(value: Any?): String =
        // A one-element array is the portable way to serialize any value on Android and the JVM.
        if (value == null || value == JSONObject.NULL) {
            "null"
        } else {
            JSONArray().put(value).toString().let { it.substring(1, it.length - 1) }
        }
}
