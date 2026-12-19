package dev.zerotermux.plugins.data

import android.util.Log
import dev.zerotermux.common.GuardKind
import dev.zerotermux.common.RepairMode
import dev.zerotermux.common.withCrashGuard
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.profileFor
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.PluginHookEvent
import dev.zerotermux.plugins.PluginKind
import dev.zerotermux.plugins.PluginSessionContext
import dev.zerotermux.plugins.SCRIPT_HOST_RUNTIMES
import dev.zerotermux.plugins.scriptsApplyTo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Runs plugin lifecycle hooks (`hook.environment.*`, `hook.session.opened`) at the
 * environment and session lifecycle points. Every hook has a bounded timeout; failures
 * and timeouts are recorded to [PluginRunRecords] via [PluginRuntime.call] and never
 * block the environment or session from proceeding. Hooks never run in repair mode.
 */
internal class PluginLifecycleHooks(
    private val runtime: PluginRuntime,
    private val plugins: StateFlow<List<InstalledPlugin>>,
    private val profiles: StateFlow<List<RuntimeProfile>>,
    private val scope: CoroutineScope,
    private val repairMode: () -> Boolean = { RepairMode.requested },
) {
    /**
     * Runs every matching plugin's hook for [event] sequentially with a bounded timeout,
     * swallowing errors and timeouts so the caller is never blocked.
     */
    suspend fun runHooks(
        event: PluginHookEvent,
        environment: LinuxEnvironment,
        session: PluginSessionContext? = null,
    ) {
        if (repairMode()) return
        if (environment.runtime !in SCRIPT_HOST_RUNTIMES) return
        val profile = profiles.value.profileFor(environment)
        val candidates = plugins.value.filter { plugin ->
            plugin.enabled &&
                plugin.appliesTo(environment) &&
                plugin.manifest.scriptsApplyTo(environment, profile) &&
                event in plugin.manifest.contributions.hooks
        }
        if (candidates.isEmpty()) return
        val kind = event.toPluginKind()
        for (plugin in candidates) {
            val script = plugin.manifest.contributions.hooks[event] ?: continue
            try {
                val outcome = withTimeoutOrNull(HOOK_TIMEOUT_MS + 1_000L) {
                    // A hook is the old form of an interception link: the app's operation waits
                    // on it, and the host reads and records what the script answered.
                    withCrashGuard(plugin.id, GuardKind.Interception) {
                        runtime.call(
                            plugin = plugin,
                            environment = environment,
                            profile = profile,
                            kind = kind,
                            script = script,
                            timeoutMs = HOOK_TIMEOUT_MS,
                            session = session,
                            contributionId = event.wireName,
                        )
                    }
                }
                if (outcome == null) {
                    Log.w(TAG, "hook ${event.wireName} timed out for ${plugin.id}")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "hook ${event.wireName} failed for ${plugin.id}", e)
            }
        }
    }

    /** Launches [runHooks] asynchronously on [scope] without waiting for completion. */
    fun launchHooks(
        event: PluginHookEvent,
        environment: LinuxEnvironment,
        session: PluginSessionContext? = null,
    ) {
        if (repairMode()) return
        scope.launch {
            runHooks(event, environment, session)
        }
    }

    companion object {
        private const val TAG = "PluginLifecycleHooks"
        const val HOOK_TIMEOUT_MS = 10_000L
    }
}

internal fun PluginHookEvent.toPluginKind(): PluginKind = when (this) {
    PluginHookEvent.EnvironmentCreated -> PluginKind.HookEnvironmentCreated
    PluginHookEvent.EnvironmentBeforeStart -> PluginKind.HookEnvironmentBeforeStart
    PluginHookEvent.EnvironmentStarted -> PluginKind.HookEnvironmentStarted
    PluginHookEvent.EnvironmentBeforeStop -> PluginKind.HookEnvironmentBeforeStop
    PluginHookEvent.SessionOpened -> PluginKind.HookSessionOpened
}
