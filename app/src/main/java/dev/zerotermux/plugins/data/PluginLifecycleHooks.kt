package dev.zerotermux.plugins.data

import android.util.Log
import dev.zerotermux.common.GuardKind
import dev.zerotermux.common.withCrashGuard
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.PluginCallResult
import dev.zerotermux.plugins.PluginHookEvent
import dev.zerotermux.plugins.PluginKind
import dev.zerotermux.plugins.PluginSessionContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** Runs one hook script to its answer; [PluginRuntime.call] in the app. */
internal fun interface HookScript {
    suspend fun run(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        event: PluginHookEvent,
        script: String,
        timeoutMs: Long,
        session: PluginSessionContext?,
    ): PluginCallResult
}

/**
 * Runs one plugin's lifecycle hook (`hook.environment.*`, `hook.session.opened`): the link a
 * schema 2 hook translates to, which [PluginRegionChains] keeps innermost in the environment
 * and session regions. Every run has a bounded timeout; failures and timeouts are recorded
 * to [PluginRunRecords] through [PluginRuntime.call], logged here, and never hold up the
 * environment or session.
 */
internal class PluginLifecycleHooks(
    private val hookScript: HookScript,
    private val timeoutMs: Long = HOOK_TIMEOUT_MS,
) {
    constructor(runtime: PluginRuntime) : this(
        HookScript { plugin, environment, profile, event, script, timeoutMs, session ->
            // A hook is the old form of an interception link: the app's operation waits
            // on it, and the host reads and records what the script answered.
            withCrashGuard(plugin.id, GuardKind.Interception) {
                runtime.call(
                    plugin = plugin,
                    environment = environment,
                    profile = profile,
                    kind = event.toPluginKind(),
                    script = script,
                    timeoutMs = timeoutMs,
                    session = session,
                    contributionId = event.wireName,
                )
            }
        },
    )

    /** Runs [plugin]'s [script] for [event], swallowing its failure or timeout so the caller goes on. */
    suspend fun run(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        event: PluginHookEvent,
        script: String,
        session: PluginSessionContext?,
    ) {
        try {
            val outcome = withTimeoutOrNull(timeoutMs + 1_000L) {
                hookScript.run(plugin, environment, profile, event, script, timeoutMs, session)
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
