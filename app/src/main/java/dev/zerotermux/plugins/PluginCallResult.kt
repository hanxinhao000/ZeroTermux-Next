package dev.zerotermux.plugins

/**
 * The outcome of one plugin script call as the interface needs it: a usable
 * response, a failure with a message fit for people, or "this environment cannot
 * host plugin scripts at all".
 */
internal sealed interface PluginCallResult {
    /**
     * The script answered with a valid protocol response; [PluginResponse.ok] says whether
     * it succeeded. The response may carry pending modifications — [PluginResponse.apply]
     * and [PluginResponse.environment] — which the app confirms with the person before
     * writing; an `environment` change only survives when the plugin declared
     * `modify-environment`.
     */
    data class Responded(
        val response: PluginResponse,
        /** Whether this run's `notify` was refused because notifications are off. */
        val notifyRefused: Boolean = false,
    ) : PluginCallResult

    /**
     * The call failed; [kind] is null when the launch itself failed (bad spec, spawn
     * error). [message] is only the script's declared error; the interface words the
     * failure itself per [kind], and raw stderr stays in the log. [open] carries a URI
     * the script still asked to open on an `ok: false` answer. [notifyRefused] is set
     * when this run's `notify` was refused because notifications are off.
     */
    data class Failed(
        val kind: ScriptFailureKind?,
        val message: String?,
        val open: String? = null,
        val notifyRefused: Boolean = false,
    ) : PluginCallResult

    /** The environment has no files or a runtime that cannot host plugin scripts. */
    data object Unsupported : PluginCallResult
}

/** A panel the app can draw: parsed schema plus the data panel.load returned. */
internal data class PluginPanelData(
    val schema: PanelSchema,
    /** Values to prefill the form; keys match [PanelField.key]. */
    val values: Map<String, Any?>,
    val items: List<PanelItem>,
)

/** The outcome of loading a panel: ready to show, failed, or unsupported here. */
internal sealed interface PluginPanelResult {
    data class Ready(val panel: PluginPanelData) : PluginPanelResult
    /**
     * [message] is the script's own error or failure text when there is one. [failure] names a
     * failure on the runtime's side (the script timed out or crashed, the panel's schema or
     * options were unusable) as a stable lowercase id; it is null when the plugin answered
     * that it failed, which is the plugin's own outcome rather than a fault to report.
     */
    data class Failed(
        val message: String?,
        val failure: String?,
        /** The script's failure kind, for the reason text; null when the failure was not the script's run. */
        val kind: ScriptFailureKind? = null,
    ) : PluginPanelResult
    data object Unsupported : PluginPanelResult
}
