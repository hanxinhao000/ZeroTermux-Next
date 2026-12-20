package dev.zerotermux.app

import android.content.Context
import android.util.Log
import dev.zerotermux.BuildConfig
import dev.zerotermux.ai.data.AiKeyStore
import dev.zerotermux.ai.data.AiSettingsStore
import dev.zerotermux.ai.data.AiStores
import dev.zerotermux.ai.data.RealAi
import dev.zerotermux.plugins.data.PluginHosts
import dev.zerotermux.ssh.SshConnection
import dev.zerotermux.ssh.data.SshSessions
import dev.zerotermux.terminal.TerminalWorkspace
import dev.zerotermux.terminal.data.RealSessions
import dev.zerotermux.terminal.data.TerminalRenderingFile
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Process-wide AI settings, client, and terminal workspace shared between the app UI
 * ([PrototypeViewModel]) and the MCP / remote-web backend ([AppMcpAiOps]) so settings
 * changes and per-session AI conversations stay unified across phone and browser.
 */
internal object AppAiHost {
    private const val TAG = "AppAiHost"
    @Volatile
    private var clientInstance: RealAi? = null

    @Volatile
    private var workspaceInstance: TerminalWorkspace? = null

    private val workspaceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    fun keys(context: Context): AiKeyStore = AiStores.keys(context)

    fun settings(context: Context): AiSettingsStore = AiStores.settings(context)

    fun client(context: Context): RealAi {
        val existing = clientInstance
        if (existing != null) return existing
        val app = context.applicationContext
        return synchronized(this) {
            clientInstance ?: RealAi(keys(app), settings(app).settings) { connection, limit ->
                settings(app).learnContextLength(connection, limit)
            }.also { clientInstance = it }
        }
    }

    /** Debug builds only: the internal rendering test entry, read once off the main thread. */
    private fun applyRenderingFile(app: Context, workspace: TerminalWorkspace) {
        workspaceScope.launch {
            try {
                withContext(Dispatchers.IO) { TerminalRenderingFile.read(app) }?.let(workspace::applyRendering)
            } catch (e: TerminalRenderingFile.Invalid) {
                Log.w(TAG, "${TerminalRenderingFile.NAME} not applied: ${e.message}")
            } catch (e: IOException) {
                Log.w(TAG, "${TerminalRenderingFile.NAME} could not be read", e)
            }
        }
    }

    fun workspace(context: Context): TerminalWorkspace {
        val existing = workspaceInstance
        if (existing != null) return existing
        val app = context.applicationContext
        return synchronized(this) {
            workspaceInstance ?: run {
                val aiStore = settings(app)
                val plugins = PluginHosts.store(app)
                val sshSessions = SshSessions.host(app)
                TerminalWorkspace(
                    workspaceScope,
                    screenTextEnabled = { aiStore.settings.value.ready },
                    cursorBlinkEnabled = { plugins.cursorBlink.value },
                    scrollbackLines = { plugins.scrollbackLines.value },
                    chatOps = client(app),
                    // Local session keys are their ids; SSH keys are not numbers and get none.
                    streams = { key -> key.toLongOrNull()?.let { RealSessions.host(app).streams(it) } },
                    termux = { key -> key.toLongOrNull()?.let { RealSessions.host(app).isTermux(it) } == true },
                ).also { ws ->
                    ws.linkAlive = { key ->
                        val session = sshSessions.records.value.find { it.id == key }
                        session == null || session.connection == SshConnection.Connected
                    }
                    workspaceInstance = ws
                    if (BuildConfig.DEBUG_TOOLS) applyRenderingFile(app, ws)
                }
            }
        }
    }
}
