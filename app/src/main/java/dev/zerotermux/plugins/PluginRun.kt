package dev.zerotermux.plugins

/**
 * How a user-triggered script contribution runs (plugin protocol 2): `background` keeps the
 * call inside the app's operation registry — it survives the panel or page closing and can be
 * cancelled — while `session` opens a real terminal session in the environment running the
 * script with the request on a file instead of standard input. Background is the default.
 */
internal enum class PluginRunMode(val wireName: String) {
    Background("background"),
    Session("session"),
    ;

    companion object {
        /** The mode a manifest's `run` value names, or null when it names something else. */
        fun parse(value: String): PluginRunMode? = entries.firstOrNull { it.wireName == value }
    }
}

/** The latest progress a background run reported; [Unknown] means none arrived yet. */
internal sealed interface PluginRunProgress {
    data object Unknown : PluginRunProgress

    /** `{"progress": null}`: the script cannot say how far along it is. */
    data object Indeterminate : PluginRunProgress
    data class Fraction(val value: Double) : PluginRunProgress
}

/** How a background run ended; [Interrupted] is only produced after the process died. */
internal sealed interface PluginRunResult {
    /**
     * The script answered `ok: true`; [message] and [open] come from that response when
     * present. [apply] and [environment] are the pending modifications the response
     * asked for — the app confirms each with the person before writing it.
     */
    data class Succeeded(
        val message: String?,
        val open: String?,
        val apply: PluginTerminalApply? = null,
        val environment: PluginEnvironmentChange? = null,
        /** `ui.event`: component values, another page to show, or whether to close the page. */
        val values: Map<String, Any?>? = null,
        val page: String? = null,
        val close: Boolean? = null,
        /**
         * `ui.*` and `panel.*` answers: the list rows and choice options the response
         * carried, raw like [PluginResponse.items]/[PluginResponse.options] — the page
         * parses them with the same code a `ui.load` answer goes through.
         */
        val items: List<Any?>? = null,
        val options: Map<String, Any?>? = null,
        /** Whether a `notify` call of this run was refused because notifications are off. */
        val notifyRefused: Boolean = false,
    ) : PluginRunResult

    /**
     * The script answered `ok: false`, or the call failed; [kind] is null for a script's own refusal.
     * [notifyRefused] is set when a `notify` call of this run was refused because notifications are off.
     */
    data class Failed(
        val kind: ScriptFailureKind?,
        val message: String?,
        val open: String?,
        val notifyRefused: Boolean = false,
    ) : PluginRunResult
    data object Cancelled : PluginRunResult
    data object Interrupted : PluginRunResult

    /** A `session` run's script exited; the session itself stays open in the terminal list. */
    data class SessionEnded(val exitCode: Int?) : PluginRunResult
}

/**
 * The protocol response a succeeded run stands for, rebuilt field for field so a caller
 * presenting the run's outcome as a script call's result loses nothing the script answered.
 */
internal fun PluginRunResult.Succeeded.toPluginResponse(): PluginResponse = PluginResponse(
    ok = true,
    message = message,
    open = open,
    apply = apply,
    environment = environment,
    values = values,
    items = items,
    options = options,
    page = page,
    close = close,
)

internal sealed interface PluginRunState {
    data object Running : PluginRunState
    data class Finished(val result: PluginRunResult) : PluginRunState
}

/**
 * One user-triggered script run as the interface needs it: who asked (plugin, contribution,
 * environment), when it started, the latest progress and status events, and its terminal
 * state once finished. Held by the app-level registry so closing the panel or leaving the
 * page does not lose it; runs still going when the process dies come back as
 * [PluginRunResult.Interrupted].
 */
internal data class PluginRun(
    val id: String,
    val pluginId: String,
    /** The contributing entry's id — an action, panel or list item id. */
    val contributionId: String,
    val environmentId: Long,
    val kind: PluginKind,
    val mode: PluginRunMode,
    /** The contribution's title in both languages; the interface resolves it. */
    val title: LocalizedText?,
    /** The terminal session a `session` run opened; null for `background` runs. */
    val sessionId: Long? = null,
    val startedAt: Long,
    val progress: PluginRunProgress = PluginRunProgress.Unknown,
    val status: String? = null,
    val state: PluginRunState = PluginRunState.Running,
    val finishedAt: Long? = null,
)

/** What starting a background run produced: the registry id to follow, or why it never started. */
internal sealed interface PluginRunStart {
    data class Started(val runId: String) : PluginRunStart

    /** [kind] is null when the launch itself failed; [message] is the script's declared error. */
    data class Failed(val kind: ScriptFailureKind?, val message: String?) : PluginRunStart

    /** The environment cannot host plugin scripts at all. */
    data object Unsupported : PluginRunStart
}
