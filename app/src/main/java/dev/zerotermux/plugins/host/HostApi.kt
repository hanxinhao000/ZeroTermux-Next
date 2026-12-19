package dev.zerotermux.plugins.host

import dev.zerotermux.plugins.deps.PluginCallDenyReason

/**
 * Protocol 3 host API, transport-independent (doc: plugin-v3-protocol3, section 4): a
 * handler receives a method name and already-parsed params and returns a result or throws
 * [HostApiError]. Every method that touches data outside the plugin or a phone ability is
 * tied to exactly one [HostApiCapability]; the gate runs before params are decoded and
 * before any backend is touched. Nothing here refers to the protocol 2 parsers.
 */

/** Capability words a schema 3 manifest may declare that gate host API methods. */
internal enum class HostApiCapability(val wireName: String) {
    ReadEnvironments("read-environments"),
    ReadSessions("read-sessions"),
    Notify("notify"),
    Clipboard("clipboard"),
    Share("share"),
    Open("open"),
    PickFile("pick-file"),
    SaveFile("save-file"),
    Vibrate("vibrate"),
    Secrets("secrets"),
    Storage("storage"),
    PluginCalls("plugin-calls"),

    /** Gates the `environment` field of `ui/update`, not a method of its own. */
    ModifyEnvironment("modify-environment"),
}

/** JSON-RPC error codes of protocol 3 (section 2.7) the host API produces. */
internal object HostApiCodes {
    const val INVALID_PARAMS = -32602
    const val METHOD_NOT_FOUND = -32601
    const val INTERNAL_ERROR = -32603
    const val CAPABILITY_NOT_GRANTED = -32001
    const val NOT_AVAILABLE = -32003
    const val NOT_FOUND = -32004
    const val DENIED = -32005
    const val TOO_LARGE = -32007
    const val INVALID_STATE = -32008
    const val TIMEOUT = -32009
    const val PLUGIN_FAILED = -32050
}

/** A host API call that failed on purpose; [data] becomes the error object's `data`. */
internal class HostApiError(
    val code: Int,
    message: String,
    val data: Map<String, Any?> = emptyMap(),
) : Exception(message) {
    companion object {
        fun invalid(path: String, problem: String) = HostApiError(
            HostApiCodes.INVALID_PARAMS,
            "invalid params",
            mapOf("problems" to listOf(mapOf("path" to path, "problem" to problem))),
        )

        fun notAvailable(reason: String, message: String) =
            HostApiError(HostApiCodes.NOT_AVAILABLE, message, mapOf("reason" to reason))

        fun notFound(what: String, message: String = "$what not found") =
            HostApiError(HostApiCodes.NOT_FOUND, message, mapOf("what" to what))

        fun denied(reason: String, message: String) =
            HostApiError(HostApiCodes.DENIED, message, mapOf("reason" to reason))
    }
}

/** The error `plugin/call` answers when the dependency rules refuse [reason]. */
internal fun pluginCallDeniedError(reason: PluginCallDenyReason): HostApiError = when (reason) {
    PluginCallDenyReason.UnknownPlugin -> HostApiError.notFound("plugin")
    PluginCallDenyReason.NotDeclared -> HostApiError.denied("not-declared", "dependency not declared")
    PluginCallDenyReason.VersionTooLow ->
        HostApiError.denied("version-too-low", "dependency version too low")
    PluginCallDenyReason.NotExported -> HostApiError.denied("not-exported", "operation not exported")
}

/** The error `plugin/call` answers for a disabled target. */
internal fun pluginCallDisabledError(): HostApiError =
    HostApiError.denied("disabled", "target plugin is disabled")

/** The environment a plugin instance runs in, as `environment/get` reports it. */
internal data class HostEnvironmentInfo(
    val id: Long,
    val name: String,
    val osId: String,
    val osIdLike: List<String>,
    val osVersionId: String,
    val runtime: String,
    val root: Boolean,
    /** `installing`, `stopped`, `starting`, `running`, `stopping`, `failed` or `unavailable`. */
    val state: String,
)

/** A local terminal session, as `session/get` reports it; never any content. */
internal data class HostSessionInfo(
    val id: Long,
    val number: Int,
    val environmentId: Long,
    val title: String?,
    /** `person`, `remote`, `ai`, `mcp` or `plugin`. */
    val origin: String,
    val startedAt: Long,
    val ended: Boolean,
)

/** Environment queries for one instance; the implementation scopes them to the plugin. */
internal interface HostApiEnvironments {
    /** The environment the instance runs in. */
    fun current(): HostEnvironmentInfo

    /** Environments the plugin applies to. */
    fun list(): List<HostEnvironmentInfo>
}

/** Session queries for one instance; both answer only for the instance's environment, SSH excluded. */
internal interface HostApiSessions {
    fun get(id: Long): HostSessionInfo?
    fun list(): List<HostSessionInfo>
}

/** Pushes a `ui/update` into a page instance this plugin's process feeds. */
internal fun interface HostApiViews {
    /**
     * [fields] holds the update's members (`values`, `items`, ...). Throws [HostApiError]
     * `-32004` for an unknown view and `-32008` for a closed one.
     */
    fun update(view: String, fields: Map<String, Any?>)
}

/**
 * Bridge for `plugin/call`. Implementations apply the dependency rules, run the target
 * (protocol 3 `export/call` or a protocol 2 call) and throw [HostApiError] for refusals,
 * target failures (`-32050`) and the 60 second timeout (`-32009`).
 */
internal fun interface HostApiPluginCalls {
    suspend fun call(plugin: String, operation: String, args: Map<String, Any?>): Any?
}

/** Receives accepted `log/write` records; [droppedBefore] counts records the rate limit discarded just before. */
internal fun interface HostApiLogSink {
    fun write(level: HostApiLogLevel, message: String, data: Any?, droppedBefore: Int)
}

internal enum class HostApiLogLevel(val wireName: String) {
    Debug("debug"), Info("info"), Warn("warn"), Error("error")
}

/** Which method needs which capability; null marks a protocol method that needs none. */
internal object HostApiMethods {
    private val capabilities: Map<String, HostApiCapability?> = mapOf(
        "environment/get" to HostApiCapability.ReadEnvironments,
        "environment/list" to HostApiCapability.ReadEnvironments,
        "session/get" to HostApiCapability.ReadSessions,
        "session/list" to HostApiCapability.ReadSessions,
        "phone/notify" to HostApiCapability.Notify,
        "phone/readClipboard" to HostApiCapability.Clipboard,
        "phone/writeClipboard" to HostApiCapability.Clipboard,
        "phone/share" to HostApiCapability.Share,
        "phone/open" to HostApiCapability.Open,
        "phone/pickFile" to HostApiCapability.PickFile,
        "phone/saveFile" to HostApiCapability.SaveFile,
        "phone/vibrate" to HostApiCapability.Vibrate,
        "secret/get" to HostApiCapability.Secrets,
        "storage/get" to HostApiCapability.Storage,
        "storage/set" to HostApiCapability.Storage,
        "storage/delete" to HostApiCapability.Storage,
        "storage/list" to HostApiCapability.Storage,
        "plugin/call" to HostApiCapability.PluginCalls,
        "ui/update" to null,
        "event/subscribe" to null,
        "event/unsubscribe" to null,
        "log/write" to null,
    )

    fun handles(method: String): Boolean = method in capabilities

    /** The capability [method] needs, or null for protocol methods and unknown names. */
    fun capabilityOf(method: String): HostApiCapability? = capabilities[method]
}
