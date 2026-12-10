package dev.zerotermux.plugins.data

import org.json.JSONObject

/**
 * One event line of a JSON-Lines script protocol. Calls whose process keeps running
 * after its response — `service.start` today, `run: "background"` scripts under protocol
 * v2 — report progress, a status line or an openable link this way; the line carrying
 * "ok" is the response instead and never an event. This is the single place event lines
 * are parsed; the run task's background runner shares it.
 */
internal sealed interface PluginScriptEvent {
    /** `{"status": "..."}` — a one-line status that replaces the previous one. */
    data class Status(val text: String) : PluginScriptEvent

    /** `{"open": "<uri>"}` — an address the interface may offer to open; replaces the previous one. */
    data class Open(val uri: String) : PluginScriptEvent

    /** `{"progress": 0.4}` — 0 to 1; an explicit null inside the event means indeterminate. */
    data class Progress(val value: Double?) : PluginScriptEvent
}

/** The event a complete JSON-Lines line carries, or null when it is none of the three. */
internal fun parseScriptEvent(line: String): PluginScriptEvent? {
    val json = runCatching { JSONObject(line) }.getOrNull() ?: return null
    (json.opt("status") as? String)?.takeIf { it.isNotEmpty() }
        ?.let { return PluginScriptEvent.Status(it) }
    (json.opt("open") as? String)?.takeIf { it.isNotEmpty() }
        ?.let { return PluginScriptEvent.Open(it) }
    if (json.has("progress")) {
        if (json.isNull("progress")) return PluginScriptEvent.Progress(null)
        return (json.opt("progress") as? Number)?.let { PluginScriptEvent.Progress(it.toDouble()) }
    }
    return null
}

/** Whether [line] is a JSON object carrying "ok" — the response line of a JSON-Lines call. */
internal fun isResponseLine(line: String): Boolean =
    runCatching { JSONObject(line).has("ok") }.getOrDefault(false)
