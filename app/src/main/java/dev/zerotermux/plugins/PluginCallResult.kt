package dev.zerotermux.plugins

/**
 * The outcome of one plugin script call as the interface needs it: a usable
 * response, a failure with a message fit for people, or "this environment cannot
 * host plugin scripts at all".
 */
internal sealed interface PluginCallResult {
    /** The script answered with a valid protocol response; [PluginResponse.ok] says whether it succeeded. */
    data class Responded(val response: PluginResponse) : PluginCallResult

    /**
     * The call failed; [kind] is null when the launch itself failed (bad spec, spawn
     * error). [message] is only the script's declared error; the interface words the
     * failure itself per [kind], and raw stderr stays in the log. [open] carries a URI
     * the script still asked to open on an `ok: false` answer.
     */
    data class Failed(val kind: ScriptFailureKind?, val message: String?, val open: String? = null) : PluginCallResult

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
    data class Failed(val message: String?, val failure: String?) : PluginPanelResult
    data object Unsupported : PluginPanelResult
}
