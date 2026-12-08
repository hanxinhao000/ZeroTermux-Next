package dev.zerotermux.plugins.data

import org.json.JSONTokener

/**
 * Deepest JSON nesting plugin documents may have. org.json parses recursively, so an
 * unbounded document can overflow the stack; every plugin-facing parse goes through
 * [parseJsonDocument], which rejects anything deeper before the parser sees it.
 */
internal const val MAX_JSON_DEPTH = 100

/** The outcome of [parseJsonDocument]. */
internal sealed interface JsonDocument {
    /** Exactly one JSON value; [value] is null for the `null` literal. */
    data class Parsed(val value: Any?) : JsonDocument

    /** Not exactly one JSON value, or nested too deeply; [detail] says why for logs. */
    data class Invalid(val detail: String) : JsonDocument
}

/**
 * Reads [text] as exactly one JSON value: nothing may precede or follow it, and nesting
 * stays under [MAX_JSON_DEPTH]. Plugin manifests, script responses and data files all
 * parse through here so a malformed document can never take the parser down with it.
 */
internal fun parseJsonDocument(text: String): JsonDocument {
    if (exceedsJsonDepth(text, MAX_JSON_DEPTH)) {
        return JsonDocument.Invalid("JSON nested too deeply")
    }
    return try {
        val tokener = JSONTokener(text)
        val value = tokener.nextValue()
        // JSONTokener.more() does not skip whitespace on Android (it is a raw
        // pos < length check there), so the end of input is probed with
        // nextClean(), which both implementations answer with '\0' once only
        // whitespace and comments remain.
        if (tokener.nextClean() != '\u0000') {
            JsonDocument.Invalid("content after the JSON value")
        } else {
            JsonDocument.Parsed(value)
        }
    } catch (e: Exception) {
        JsonDocument.Invalid(e.message ?: "malformed JSON")
    }
}

/**
 * Whether [text] nests `{`/`[` deeper than [maxDepth]. Brackets inside strings do not
 * count; the scan is a plain character pass, so it never recurses.
 */
internal fun exceedsJsonDepth(text: String, maxDepth: Int): Boolean {
    var depth = 0
    var inString = false
    var escaped = false
    for (c in text) {
        when {
            inString -> when {
                escaped -> escaped = false
                c == '\\' -> escaped = true
                c == '"' -> inString = false
            }
            c == '"' -> inString = true
            c == '{' || c == '[' -> {
                depth++
                if (depth > maxDepth) return true
            }
            c == '}' || c == ']' -> depth--
        }
    }
    return false
}
