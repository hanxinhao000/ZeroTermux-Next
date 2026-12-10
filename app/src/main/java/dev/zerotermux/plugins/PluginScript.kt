package dev.zerotermux.plugins

/**
 * The call protocol between the app and plugin scripts, version 2 (doc/plugins.md, Script
 * protocol). The app writes one JSON request object to the script's standard input — or a
 * request file for session runs — plus the `ZT_*` environment variables, and reads JSON
 * Lines back from its standard output: event lines while it runs and a final line carrying
 * `ok` as the response. Standard error goes to the log. Scripts run inside an environment
 * as the user, launched through the runtime engines by the data layer.
 *
 * JSON values in request `values`, [PluginResponse.values] and [PluginResponse.items]
 * are plain Kotlin data: strings, booleans, numbers, null, maps and lists. Numbers keep
 * the type org.json parsed them into (Integer, Long or Double); callers should read them
 * as [Number].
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
}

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
    /** A URI the interface may offer to open once the person confirms it (doc/plugins.md). */
    val open: String? = null,
)

/**
 * A non-response line of a script's standard output (protocol 2): every line is one JSON
 * object, the one carrying `ok` is the final response and the rest are events. Events may
 * appear in any call kind; which ones a caller acts on is its own choice.
 */
internal sealed interface PluginScriptEvent {
    /** 0 to 1 completion; [value] null means the script cannot say how far it is. */
    data class Progress(val value: Double?) : PluginScriptEvent

    /** One line of status text; each new one replaces the previous. */
    data class Status(val text: String) : PluginScriptEvent

    /** A URI the script wants opened; the latest one replaces the previous (services). */
    data class Open(val uri: String) : PluginScriptEvent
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
    /** Standard output ended without a line carrying `ok`. */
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

/** The outcome of a background run once its process ended. */
internal sealed interface BackgroundScriptResult {
    data class Responded(val response: PluginResponse) : BackgroundScriptResult
    data class Failed(val failure: ScriptFailure) : BackgroundScriptResult

    /** The person cancelled the run; kept apart from [Failed] so it is not reported as an error. */
    data object Cancelled : BackgroundScriptResult
}
