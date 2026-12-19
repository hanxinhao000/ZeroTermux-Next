package dev.zerotermux.plugins.data

import android.util.Log
import dev.zerotermux.common.GuardKind
import dev.zerotermux.common.RepairMode
import dev.zerotermux.common.withCrashGuard
import dev.zerotermux.environment.EnvironmentSnapshot
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.environment.profileFor
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.PluginKind
import dev.zerotermux.plugins.PluginSessionContext
import dev.zerotermux.plugins.SCRIPT_HOST_RUNTIMES
import dev.zerotermux.plugins.TerminalPluginStatus
import dev.zerotermux.plugins.scriptsApplyTo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Manages resident `terminalStatus` scripts for open terminal sessions. While a session
 * is open and not in repair mode, each applicable enabled plugin declaring
 * `contributes.terminalStatus` runs its script; `{"status", "action"}` lines update
 * [statuses] per session id, and closing the session stops the script process.
 */
internal class PluginTerminalStatusManager(
    private val runtime: PluginRuntime,
    private val plugins: StateFlow<List<InstalledPlugin>>,
    private val environments: StateFlow<EnvironmentSnapshot>,
    private val profiles: StateFlow<List<RuntimeProfile>>,
    private val scope: CoroutineScope,
    private val repairMode: () -> Boolean = { RepairMode.requested },
) {
    private data class Key(val sessionId: Long, val pluginId: String)

    private data class RunningEntry(
        val script: String,
        val call: PluginScriptRunner.PersistentScriptCall?,
        val job: Job,
    )

    private val mutex = Mutex()
    private val running = mutableMapOf<Key, RunningEntry>()

    private val _statuses = MutableStateFlow<Map<Long, List<TerminalPluginStatus>>>(emptyMap())

    /** Live status entries per open terminal session id. */
    val statuses: StateFlow<Map<Long, List<TerminalPluginStatus>>> = _statuses.asStateFlow()

    init {
        scope.launch {
            combine(environments, plugins, profiles) { envSnap, pluginList, profileList ->
                Triple(envSnap, pluginList, profileList)
            }.collect { (envSnap, pluginList, profileList) ->
                reconcile(envSnap, pluginList, profileList)
            }
        }
    }

    /** Stops the status scripts for [sessionId] immediately when the session closes. */
    fun onSessionClosed(sessionId: Long) {
        scope.launch {
            mutex.withLock {
                val keys = running.keys.filter { it.sessionId == sessionId }
                for (key in keys) {
                    val entry = running.remove(key) ?: continue
                    entry.job.cancel()
                    entry.call?.let { call -> withContext(Dispatchers.IO) { call.close() } }
                }
                removeSessionStatuses(sessionId)
            }
        }
    }

    private suspend fun reconcile(
        envSnap: EnvironmentSnapshot,
        pluginList: List<InstalledPlugin>,
        profileList: List<RuntimeProfile>,
    ) {
        val desired = linkedMapOf<Key, DesiredEntry>()
        if (!repairMode()) {
            val envById = envSnap.environments.associateBy { it.id }
            for (session in envSnap.terminals) {
                val env = envById[session.environmentId] ?: continue
                if (env.runtime !in SCRIPT_HOST_RUNTIMES) continue
                val profile = profileList.profileFor(env)
                for (plugin in pluginList) {
                    val statusDecl = plugin.manifest.contributions.terminalStatus ?: continue
                    if (!plugin.enabled || !plugin.appliesTo(env)) continue
                    if (!plugin.manifest.scriptsApplyTo(env, profile)) continue
                    desired[Key(session.id, plugin.id)] = DesiredEntry(
                        session = session,
                        environment = env,
                        profile = profile,
                        plugin = plugin,
                        script = statusDecl.script,
                    )
                }
            }
        }
        mutex.withLock {
            val toStop = running.keys.filter { key ->
                val want = desired[key]
                want == null || running[key]?.script != want.script
            }
            for (key in toStop) {
                val entry = running.remove(key) ?: continue
                entry.job.cancel()
                entry.call?.let { call -> withContext(Dispatchers.IO) { call.close() } }
                removePluginStatus(key.sessionId, key.pluginId)
            }
            for ((key, want) in desired) {
                if (key in running) continue
                running[key] = startEntry(key, want)
            }
        }
    }

    private fun startEntry(key: Key, want: DesiredEntry): RunningEntry {
        var startedCall: PluginScriptRunner.PersistentScriptCall? = null
        // awaitExit/close block on Process.waitFor, so the job must not inherit the
        // caller's main-thread scope.
        val job = scope.launch(Dispatchers.IO) {
            try {
                val call = runtime.startResident(
                    plugin = want.plugin,
                    environment = want.environment,
                    profile = want.profile,
                    kind = PluginKind.TerminalStatus,
                    script = want.script,
                    session = PluginSessionContext(want.session.title, want.environment.id),
                ) { line ->
                    // Each line is the host decoding and publishing what the script sent; the
                    // resident process itself runs outside the app and is not guarded.
                    withCrashGuard(want.plugin.id, GuardKind.Message) {
                        val parsed = PluginScriptProtocol.decodeTerminalStatus(line) ?: return@withCrashGuard
                        updateStatus(
                            sessionId = key.sessionId,
                            status = TerminalPluginStatus(
                                pluginId = want.plugin.id,
                                pluginName = want.plugin.manifest.name,
                                status = parsed.status,
                                action = parsed.action,
                            ),
                        )
                    }
                }
                if (call == null) {
                    mutex.withLock { running.remove(key) }
                    return@launch
                }
                val stillWanted = mutex.withLock {
                    val current = running[key]
                    if (current == null || current.script != want.script) {
                        false
                    } else {
                        startedCall = call
                        running[key] = current.copy(call = call)
                        true
                    }
                }
                if (!stillWanted) {
                    call.close()
                    return@launch
                }
                call.awaitExit()
            } catch (e: CancellationException) {
                startedCall?.close()
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "terminalStatus failed for ${key.pluginId}", e)
            } finally {
                startedCall?.close()
            }
        }
        return RunningEntry(script = want.script, call = null, job = job)
    }

    private fun updateStatus(sessionId: Long, status: TerminalPluginStatus) {
        val current = _statuses.value
        val existing = current[sessionId].orEmpty()
        val updated = existing.filterNot { it.pluginId == status.pluginId } + status
        _statuses.value = current + (sessionId to updated)
    }

    private fun removePluginStatus(sessionId: Long, pluginId: String) {
        val current = _statuses.value
        val existing = current[sessionId] ?: return
        val filtered = existing.filterNot { it.pluginId == pluginId }
        _statuses.value = if (filtered.isEmpty()) current - sessionId else current + (sessionId to filtered)
    }

    private fun removeSessionStatuses(sessionId: Long) {
        if (sessionId in _statuses.value) {
            _statuses.value = _statuses.value - sessionId
        }
    }

    private data class DesiredEntry(
        val session: TerminalSession,
        val environment: LinuxEnvironment,
        val profile: RuntimeProfile?,
        val plugin: InstalledPlugin,
        val script: String,
    )

    companion object {
        private const val TAG = "PluginTerminalStatus"
    }
}
