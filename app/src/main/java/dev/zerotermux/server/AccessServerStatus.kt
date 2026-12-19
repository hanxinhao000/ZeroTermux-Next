package dev.zerotermux.server

/**
 * The live state of the app's local-network servers — the MCP endpoint and the remote web
 * access — for the settings pages. [mcp] and [remoteAccess] report each listener
 * independently; a listener that is switched off reports `enabled = false` and every
 * runtime field at its empty value.
 */
internal data class AccessServerStatus(
    val mcp: AccessListenerStatus,
    val remoteAccess: AccessListenerStatus,
)

/**
 * One listener's state. The settings rows show [enabled], [port] and [addresses]; the
 * detail shows [connectedClients], [lastConnectedAt] and [error].
 */
internal data class AccessListenerStatus(
    /** The person's switch in settings; false means the listener should not exist. */
    val enabled: Boolean,
    /**
     * Sockets are bound and accepting on every current LAN address. False while disabled,
     * while binding is still in progress, and while [error] says why an enabled listener
     * cannot run.
     */
    val running: Boolean,
    /** The configured port from the store; meaningful even while not running. */
    val port: Int,
    /**
     * The LAN IPv4 addresses currently accepting connections, sorted. Empty while not
     * running — including the "no usable network" case, which [error] reports.
     */
    val addresses: List<String>,
    /**
     * Live TCP connections across all bound addresses. Each keep-alive connection counts
     * once; an upgraded WebSocket counts until it closes. The count is per connection,
     * not per client identity — MCP callers authenticate per request and carry no name.
     */
    val connectedClients: Int,
    /** Epoch millis of the most recent accepted connection; null before the first one. */
    val lastConnectedAt: Long?,
    /** Why an enabled listener is not running; null while running or disabled. */
    val error: AccessListenerError?,
) {
    /**
     * Whether the listener keeps the foreground service up: switched on and not held by
     * repair mode, which ends with the session and needs no process kept alive meanwhile.
     */
    val serving: Boolean get() = enabled && error != AccessListenerError.RepairMode
}

/** Why an enabled listener cannot run; the settings page maps each to its own wording. */
internal enum class AccessListenerError {
    /** Enabled, but the device currently has no usable LAN IPv4 address to bind. */
    NoNetwork,

    /** Every candidate address refused the bind — the port is taken or the socket failed. */
    BindFailed,

    /**
     * Remote access only: enabled, but the configured certificate or its private key
     * cannot serve TLS right now — none configured, or the Keystore entry is gone.
     */
    NoCertificate,

    /** The sockets bound but an accept loop died; the listener is half-dead until rebound. */
    AcceptFailed,

    /** Repair mode is on; the listener binds again when the session ends. */
    RepairMode,
}
