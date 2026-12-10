package dev.zerotermux.plugins

/**
 * The call protocol between the app and plugin scripts (doc/runtime.md, Plugins). The app
 * writes a [PluginRequest] as one JSON object to the script's standard input and
 * reads a [PluginResponse] back from its standard output; standard error goes to
 * the log. Scripts run inside an environment as the user, launched through the
 * runtime engines by the data layer.
 *
 * JSON values in [PluginRequest.values], [PluginResponse.values] and
 * [PluginResponse.items] are plain Kotlin data: strings, booleans, numbers,
 * null, maps and lists. Numbers keep the type org.json parsed them into
 * (Integer, Long or Double); callers should read them as [Number].
 */

/** What the script is asked to do; [wireName] is the request's "kind". */
internal enum class PluginKind(val wireName: String) {
    /** A "More" menu action in a terminal session. */
    Action("action"),
    /** Fill a panel's form or list. */
    PanelLoad("panel.load"),
    /** Submit the values entered in a panel. */
    PanelSubmit("panel.submit"),
    /** One line of text on the environment details page. */
    Info("info"),
    /** Create an environment of a runtime the plugin provides. */
    RuntimeCreate("runtime.create"),
    RuntimeStart("runtime.start"),
    RuntimeStop("runtime.stop"),
    RuntimeStatus("runtime.status"),
    /** One run of a background task. */
    TaskRun("task.run"),
    /** Bring one contributed service up; the script then keeps running as its supervisor. */
    ServiceStart("service.start"),
    /** Let one contributed service shut down before its process tree is killed. */
    ServiceStop("service.stop"),
}

/** The environment a script runs in, sent as the request's "environment". */
internal data class PluginEnvironmentInfo(
    val id: Long,
    val distribution: PluginEnvironment,
)

/** The JSON object written to the script's standard input. */
internal data class PluginRequest(
    val kind: PluginKind,
    val environment: PluginEnvironmentInfo,
    /** Form values, action parameters or task input; an empty object when unused. */
    val values: Map<String, Any?> = emptyMap(),
)

/**
 * The JSON object read back from the script's standard output. Only the fields
 * the protocol defines are kept; unknown fields are ignored. Which fields are
 * meaningful depends on [PluginKind]: `info` answers with [text], `panel.load`
 * with [values] and [items], `action` may add [message].
 */
internal data class PluginResponse(
    val ok: Boolean,
    /** A sentence for people when [ok] is false. */
    val error: String? = null,
    val text: String? = null,
    val message: String? = null,
    val values: Map<String, Any?>? = null,
    val items: List<Any?>? = null,
    /** `runtime.start`/`runtime.status`: the command new sessions in the environment run. */
    val command: String? = null,
    /** `runtime.status`: the runtime's own state word, such as "running" or "stopped". */
    val state: String? = null,
    /**
     * An address the interface may offer to open — `https`, `vnc`, a plugin's own scheme.
     * Any final response may carry it; [openablePluginUri] decides what survives.
     */
    val open: String? = null,
)

/** URI schemes a script's `open` may never name: they reach local content, not a handler. */
private val REFUSED_OPEN_SCHEMES = setOf("intent", "file", "content")

private val URI_SCHEME = Regex("[A-Za-z][A-Za-z0-9+.-]*")

/**
 * The open link a script response or event may hand to the interface, or null when the
 * value is absent, has no scheme, or names a refused one. Every other scheme — `https`,
 * `vnc`, a plugin's own — passes; confirming and opening it is the interface's job.
 */
internal fun openablePluginUri(raw: String?): String? {
    val uri = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val colon = uri.indexOf(':')
    if (colon <= 0) return null
    val scheme = uri.substring(0, colon)
    if (!URI_SCHEME.matches(scheme)) return null
    return if (scheme.lowercase() in REFUSED_OPEN_SCHEMES) null else uri
}

/** Why a script call failed before or without a usable response. */
internal enum class ScriptFailureKind {
    /** The script did not finish within the timeout and was killed. */
    Timeout,
    /** Standard output grew past the limit and the process was killed. */
    OutputTooLarge,
    /** The process exited with a non-zero status. */
    ExitCode,
    /** Standard output was not a valid protocol response. */
    InvalidJson,
    /** The response was valid JSON but had no usable "ok" field. */
    MissingOk,
    /** A persistent call's process exited before it could be handed to the caller. */
    EarlyExit,
}

/**
 * A failed script call. [response] and [stderrTail] keep whatever the script
 * produced anyway: a non-zero exit may still carry a JSON error reply, and the
 * stderr tail feeds the log.
 */
internal data class ScriptFailure(
    val kind: ScriptFailureKind,
    /** Process exit status; set for [ScriptFailureKind.ExitCode] and [ScriptFailureKind.EarlyExit]. */
    val exitCode: Int? = null,
    /** A valid response the script printed anyway, when one could be parsed. */
    val response: PluginResponse? = null,
    /** The tail of the script's standard error, kept for the log only. */
    val stderrTail: String = "",
    /** Why the output was rejected, for the log, when [kind] is [ScriptFailureKind.InvalidJson]. */
    val detail: String? = null,
)

/** The outcome of one script call. */
internal sealed interface PluginScriptResult {
    /**
     * The script answered with a valid protocol response; [PluginResponse.ok]
     * says whether the script considered the call successful. An `ok: false`
     * answer is still a response, not a [Failed].
     */
    data class Responded(val response: PluginResponse) : PluginScriptResult

    /** The call failed; [failure] carries the kind and whatever output existed. */
    data class Failed(val failure: ScriptFailure) : PluginScriptResult
}
