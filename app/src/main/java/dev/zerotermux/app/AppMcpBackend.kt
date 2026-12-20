package dev.zerotermux.app

import android.content.Context
import dev.zerotermux.mcp.data.McpBackend
import dev.zerotermux.mcp.data.McpConfirmationEntry
import dev.zerotermux.mcp.data.McpConfirmationGate
import kotlinx.coroutines.flow.StateFlow

/**
 * The app's [McpBackend]: the operations the MCP tools call, assembled over the same
 * backends the interface uses. The per-zone implementations land one feature area at
 * a time; until a zone's implementation exists its operations answer
 * `McpFailReason.Unsupported` rather than failing silently, which is the contract the
 * ops interfaces define for operations the build cannot serve yet.
 *
 * [confirmations] is the person-facing rendezvous `sessions/run-command` waits on;
 * its [pendingConfirmations] flow is what the notification and terminal-page wiring
 * observes, carrying each request's service name, session, command, expiration time,
 * and `answer(approved)` callback.
 */
internal object AppMcpBackend {
    private val confirmations = McpConfirmationGate()

    /** Command confirmations currently waiting for the person on the device, oldest first. */
    val pendingConfirmations: StateFlow<List<McpConfirmationEntry>>
        get() = confirmations.entries

    fun create(context: Context): McpBackend {
        val app = context.applicationContext
        return McpBackend(
            environments = AppMcpEnvironmentOps.create(app),
            sessions = AppMcpSessionOps.create(app),
            files = AppMcpFileOps.create(app),
            ssh = AppMcpSshOps.create(app),
            plugins = AppMcpPluginOps.create(app),
            sync = AppMcpSyncOps.create(app),
            profiles = AppMcpProfileOps.create(app),
            settings = AppMcpSettingsOps.create(app),
            access = AppMcpAccessOps.create(app),
            ai = AppMcpAiOps.create(app),
            pluginTools = AppMcpPluginToolProvider.create(app),
            confirmations = confirmations,
            maintenance = {
                if (dev.zerotermux.environment.data.ExportGate.exclusive) {
                    "All data is being exported or imported. Try again when it has finished."
                } else {
                    null
                }
            },
        )
    }
}
