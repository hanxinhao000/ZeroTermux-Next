package dev.zerotermux.app

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import dev.zerotermux.remote.data.PairingManager
import dev.zerotermux.server.AccessServerStatus
import dev.zerotermux.server.data.AccessServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * The process-wide [AccessServer]: the MCP endpoint and the remote web access, created
 * on first use and kept for the process's life like `EnvironmentListing` and `RealSessions`.
 * [ensureStarted] — called once from `MainActivity.onCreate` — also owns the foreground
 * service's lifetime: while either listener is switched on the service runs and shows the
 * ongoing notification; when both are off it is stopped.
 *
 * The MCP protocol handler is the app's `AppMcpEndpointHandler` over `mcp/data`'s
 * request handler; remote access is fully wired through [AppRemoteBackend].
 */
internal object AccessServers {
    @Volatile
    private var server: AccessServer? = null

    @Volatile
    private var serviceManaged = false

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** The one access server of the process. */
    fun server(context: Context): AccessServer = server ?: synchronized(this) {
        server ?: AccessServer.create(
            context = context.applicationContext,
            remoteBackend = AppRemoteBackend.create(context),
            mcpHandler = AppMcpEndpointHandler.create(context),
            events = AppRemoteEvents.create(context),
        ).also { server = it }
    }

    /** The listeners' live status for settings pages and the foreground notification. */
    fun status(context: Context): StateFlow<AccessServerStatus> = server(context).status

    /**
     * The remote access pairing state machine — the same instance the request handler
     * redeems codes against, so a code [PairingManager.start] issues here is the one a
     * browser's `POST /api/pairing` consumes.
     */
    fun pairing(context: Context): PairingManager = server(context).pairingManager

    /**
     * Creates the server if needed and starts mirroring its status into
     * [AccessServerService]'s lifetime. Idempotent; `MainActivity` calls it on every
     * launch because the service must also come back after the process was killed while
     * a listener was enabled.
     */
    fun ensureStarted(context: Context) {
        val app = context.applicationContext
        val access = server(app)
        synchronized(this) {
            if (serviceManaged) return
            serviceManaged = true
        }
        scope.launch {
            access.status.collect { status ->
                val intent = Intent(app, AccessServerService::class.java)
                if (status.mcp.serving || status.remoteAccess.serving) {
                    ContextCompat.startForegroundService(app, intent)
                } else {
                    app.stopService(intent)
                }
            }
        }
    }
}
