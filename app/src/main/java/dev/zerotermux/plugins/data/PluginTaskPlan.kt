package dev.zerotermux.plugins.data

import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.plugins.BackgroundTaskContribution
import dev.zerotermux.plugins.InstalledPlugin

/**
 * The pure decisions behind background tasks (doc/plugins.md): which tasks should be
 * scheduled and which environments a task runs in. No Android types, so unit tests drive
 * it directly; [PluginTasks] wires the results to JobScheduler and the script runner.
 */
internal object PluginTaskPlan {

    /** The stable key a task's schedule slot, stop flag and run state share. */
    fun key(pluginId: String, taskId: String): String = "$pluginId/$taskId"

    /**
     * The tasks that should have a scheduled job right now: every enabled plugin's
     * contributions minus the ones the user stopped — and none at all in repair mode,
     * where plugin code must not run.
     */
    fun scheduled(
        plugins: List<InstalledPlugin>,
        stopped: Set<String>,
        repairMode: Boolean,
    ): List<Pair<InstalledPlugin, BackgroundTaskContribution>> {
        if (repairMode) return emptyList()
        return plugins.filter { it.enabled }.flatMap { plugin ->
            plugin.manifest.contributions.backgroundTasks
                .filter { key(plugin.id, it.id) !in stopped }
                .map { plugin to it }
        }
    }

    /**
     * The environments [task] runs in: the ones [plugin] applies to where its scripts may
     * run — the predicate keeps this pure; the caller combines `PluginRuntime::supportsScripts`
     * (runtime plus files on disk) with the manifest's `environments`/`requires` rules.
     */
    fun envsFor(
        plugin: InstalledPlugin,
        environments: List<LinuxEnvironment>,
        scriptApplies: (LinuxEnvironment) -> Boolean,
    ): List<LinuxEnvironment> =
        environments.filter { plugin.appliesTo(it) && scriptApplies(it) }
}
