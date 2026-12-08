package dev.zerotermux.plugins

/**
 * One `backgroundTasks` contribution as the plugin detail page draws it: the manifest's
 * schedule and title plus the runtime state the scheduler last recorded. Pure data — the
 * scheduler lives in `plugins/data`.
 */
internal data class PluginTaskInfo(
    val taskId: String,
    val title: LocalizedText,
    val everyMinutes: Int,
    /** The user stopped this task; it stays unscheduled until resumed. */
    val stopped: Boolean,
    /** Epoch millis of the last finished run; null when it never ran. */
    val lastRunAt: Long?,
    /** The last run's aggregate result; null when it never ran or covered no environment. */
    val lastOk: Boolean?,
    /** The first script error of the last run, for people; null on success. */
    val lastMessage: String?,
    /** How many environments the last run covered. */
    val lastEnvCount: Int,
)
