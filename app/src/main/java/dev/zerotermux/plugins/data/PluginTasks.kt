package dev.zerotermux.plugins.data

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.os.PersistableBundle
import androidx.core.content.edit
import dev.zerotermux.common.RepairMode
import dev.zerotermux.environment.data.EnvironmentListing
import dev.zerotermux.plugins.PluginCallResult
import dev.zerotermux.plugins.PluginKind
import dev.zerotermux.plugins.PluginTaskInfo
import dev.zerotermux.plugins.scriptsApplyTo
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Background tasks contributed by plugins (doc/plugins.md): each `backgroundTasks` entry is
 * a script run on a schedule inside every environment the plugin applies to. Scheduling uses
 * the framework [JobScheduler] — no WorkManager dependency — whose 15-minute floor matches
 * the manifest's minimum interval exactly; per-task stop is a job cancel plus a persisted
 * flag the reconcile respects. Run results are kept per task for the detail page.
 *
 * Repair mode schedules and runs nothing: [PluginTaskPlan.scheduled] returns empty and every
 * entry point checks [RepairMode.requested] again before touching a script.
 */
internal object PluginTasks {

    private const val PREFS = "plugin_tasks"
    private const val JOBS_PREFS = "plugin_task_jobs"

    /** Job extras carrying the task a scheduled run belongs to; [PluginTaskJobService] reads them. */
    internal const val EXTRA_PLUGIN = "pluginId"
    internal const val EXTRA_TASK = "taskId"

    /** Per-environment `task.run` timeout; a task covering many environments stays bounded. */
    private const val TASK_TIMEOUT_MS = 5 * 60_000L
    private const val MINUTE_MS = 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val started = AtomicBoolean(false)

    @Volatile
    private var runtime: PluginRuntime? = null

    private fun pluginRuntime(context: Context): PluginRuntime =
        runtime ?: synchronized(this) {
            runtime ?: PluginRuntime(context.applicationContext).also { runtime = it }
        }

    private val _states = MutableStateFlow<Map<String, List<PluginTaskInfo>>>(emptyMap())

    /** Task infos by plugin id for the detail page; refreshed on plugin and run-state changes. */
    val states: StateFlow<Map<String, List<PluginTaskInfo>>> = _states.asStateFlow()

    /**
     * Starts watching the plugin store: every plugin-list change re-plans the schedule and
     * republishes the task states. Idempotent; the view model calls it once.
     *
     * The first plan waits for the store's first scan, and none of this runs on the caller's
     * (main) thread. A plan made from the still-empty list took every task for removed: its
     * job was cancelled, then rescheduled under a new id once the scan finished, which
     * restarted its period and ran it at once, in the middle of every cold start.
     */
    fun start(context: Context) {
        if (!started.compareAndSet(false, true)) return
        val app = context.applicationContext
        scope.launch {
            val store = PluginHosts.store(app)
            store.awaitLoaded()
            store.plugins.collect {
                reconcile(app)
                refreshStates(app)
            }
        }
    }

    /** Stops or resumes one task; the schedule follows on the next reconcile. */
    fun setTaskStopped(context: Context, pluginId: String, taskId: String, stopped: Boolean) {
        val app = context.applicationContext
        val key = PluginTaskPlan.key(pluginId, taskId)
        scope.launch {
            taskPrefs(app).edit { putBoolean("stopped:$key", stopped) }
            reconcile(app)
            refreshStates(app)
        }
    }

    /** Runs one task immediately, bypassing the schedule — the manual trigger for tests. */
    fun runNow(context: Context, pluginId: String, taskId: String) {
        val app = context.applicationContext
        scope.launch { runTask(app, pluginId, taskId) }
    }

    /**
     * One scheduled run of [taskId] from [pluginId]: the script goes to every environment
     * the plugin applies to that can host scripts, sequentially, and the aggregate result —
     * first error wins — is what the detail page shows as the last run.
     */
    internal suspend fun runTask(context: Context, pluginId: String, taskId: String) {
        if (RepairMode.requested) return
        val app = context.applicationContext
        val store = PluginHosts.store(app)
        // A due job may be what started the process; its plugin is listed only after the scan.
        store.awaitLoaded()
        val plugin = store.plugins.value.firstOrNull { it.id == pluginId && it.enabled } ?: return
        val task = plugin.manifest.contributions.backgroundTasks
            .firstOrNull { it.id == taskId } ?: return
        // A job dispatched before its cancel landed still must not run a stopped task.
        if (taskPrefs(app).getBoolean("stopped:${PluginTaskPlan.key(pluginId, taskId)}", false)) return
        val environments = EnvironmentListing.backend(app).snapshot.value.environments
        // A PRoot or chroot launch cannot be built without the environment's profile, so the
        // filter and the call both resolve it the way a session does.
        val envs = PluginTaskPlan.envsFor(plugin, environments) { env ->
            pluginRuntime(app).supportsScripts(env) &&
                plugin.manifest.scriptsApplyTo(env, PluginEntrySupport.profileFor(app, env))
        }
        var ok: Boolean? = null
        var message: String? = null
        var ran = 0
        for (env in envs) {
            if (RepairMode.requested) return
            when (
                val result = pluginRuntime(app).call(
                    plugin, env, PluginEntrySupport.profileFor(app, env), PluginKind.TaskRun, task.script,
                    timeoutMs = TASK_TIMEOUT_MS,
                )
            ) {
                PluginCallResult.Unsupported -> Unit // the environment cannot host it; skip
                is PluginCallResult.Responded -> {
                    ran++
                    if (!result.response.ok) {
                        ok = false
                        if (message == null) {
                            message = result.response.error ?: result.response.message
                        }
                    } else if (ok == null) {
                        ok = true
                    }
                }
                is PluginCallResult.Failed -> {
                    ran++
                    ok = false
                    if (message == null) message = result.message
                }
            }
        }
        if (ran > 0) ok = ok ?: true
        saveRun(app, PluginTaskPlan.key(pluginId, taskId), ran, ok, message)
        refreshStates(app)
    }

    // -- schedule ----------------------------------------------------------

    /**
     * Reconciles JobScheduler with the tasks that should run: desired tasks get a periodic
     * job, everything else loses its slot. Keep matching jobs so opening the app doesn't
     * reset their periodic window. Replace jobs from older versions that weren't persisted.
     */
    @Synchronized
    private fun reconcile(context: Context) {
        val app = context.applicationContext
        val systemScheduler = app.getSystemService(JobScheduler::class.java) ?: return
        val scheduler = AndroidPluginTaskScheduler(
            systemScheduler,
            ComponentName(app, PluginTaskJobService::class.java),
        )
        val desired = PluginTaskPlan.scheduled(
            PluginHosts.store(app).plugins.value,
            stoppedKeys(app),
            RepairMode.requested,
        )
        val jobs = jobsPrefs(app)
        val desiredKeys = desired.map { PluginTaskPlan.key(it.first.id, it.second.id) }.toSet()
        // Cancel slots whose task is gone, disabled, stopped or out of repair's reach.
        val stale = jobs.all.keys.asSequence().filterIsInstance<String>()
            .filter { it != NEXT_JOB_KEY && it !in desiredKeys }
            .toList()
        stale.forEach { key ->
            val jobId = jobs.getInt(key, 0)
            jobs.edit { remove(key) }
            if (jobId != 0) scheduler.cancel(jobId)
        }
        desired.forEach { (plugin, task) ->
            val key = PluginTaskPlan.key(plugin.id, task.id)
            val jobId = jobs.getInt(key, 0).takeIf { it != 0 } ?: allocateJobId(jobs)
            if (jobs.getInt(key, 0) != jobId) jobs.edit { putInt(key, jobId) }
            scheduler.scheduleIfChanged(
                jobId,
                PluginTaskJob(plugin.id, task.id, task.everyMinutes * MINUTE_MS, persisted = true),
            )
        }
    }

    private fun allocateJobId(jobs: SharedPreferences): Int {
        val next = jobs.getInt(NEXT_JOB_KEY, FIRST_JOB_ID)
        jobs.edit { putInt(NEXT_JOB_KEY, next + 1) }
        return next
    }

    // -- state -------------------------------------------------------------

    private fun refreshStates(context: Context) {
        val app = context.applicationContext
        val plugins = PluginHosts.store(app).plugins.value
        val prefs = taskPrefs(app)
        _states.value = plugins.associate { plugin ->
            plugin.id to plugin.manifest.contributions.backgroundTasks.map { task ->
                val key = PluginTaskPlan.key(plugin.id, task.id)
                PluginTaskInfo(
                    taskId = task.id,
                    title = task.title,
                    everyMinutes = task.everyMinutes,
                    stopped = prefs.getBoolean("stopped:$key", false),
                    lastRunAt = prefs.getLongOrNull("lastRunAt:$key"),
                    lastOk = prefs.getBooleanOrNull("ok:$key"),
                    lastMessage = prefs.getString("message:$key", null),
                    lastEnvCount = prefs.getInt("envs:$key", 0),
                )
            }
        }
    }

    private fun saveRun(
        context: Context,
        key: String,
        envCount: Int,
        ok: Boolean?,
        message: String?,
    ) {
        taskPrefs(context).edit {
            putLong("lastRunAt:$key", System.currentTimeMillis())
            if (ok == null) {
                remove("ok:$key")
                remove("message:$key")
            } else {
                putBoolean("ok:$key", ok)
                if (message == null) remove("message:$key") else putString("message:$key", message)
            }
            putInt("envs:$key", envCount)
        }
    }

    private fun stoppedKeys(context: Context): Set<String> {
        val prefs = taskPrefs(context)
        return prefs.all.keys
            .asSequence()
            .filter { it.startsWith("stopped:") && prefs.getBoolean(it, false) }
            .map { it.removePrefix("stopped:") }
            .toSet()
    }

    private fun taskPrefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun jobsPrefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(JOBS_PREFS, Context.MODE_PRIVATE)

    private fun SharedPreferences.getLongOrNull(key: String): Long? =
        if (contains(key)) getLong(key, 0L) else null

    private fun SharedPreferences.getBooleanOrNull(key: String): Boolean? =
        if (contains(key)) getBoolean(key, false) else null

    private const val NEXT_JOB_KEY = "next"
    private const val FIRST_JOB_ID = 10_000
}

internal data class PluginTaskJob(
    val pluginId: String,
    val taskId: String,
    val intervalMs: Long,
    val persisted: Boolean,
)

internal interface PluginTaskScheduler {
    fun getPendingJob(jobId: Int): PluginTaskJob?
    fun schedule(jobId: Int, job: PluginTaskJob)
    fun cancel(jobId: Int)
}

internal fun PluginTaskScheduler.scheduleIfChanged(jobId: Int, job: PluginTaskJob) {
    if (getPendingJob(jobId) != job) schedule(jobId, job)
}

private class AndroidPluginTaskScheduler(
    private val scheduler: JobScheduler,
    private val service: ComponentName,
) : PluginTaskScheduler {
    override fun getPendingJob(jobId: Int): PluginTaskJob? {
        val job = scheduler.getPendingJob(jobId) ?: return null
        if (job.service != service || !job.isPeriodic) return null
        val pluginId = job.extras.getString(PluginTasks.EXTRA_PLUGIN) ?: return null
        val taskId = job.extras.getString(PluginTasks.EXTRA_TASK) ?: return null
        return PluginTaskJob(pluginId, taskId, job.intervalMillis, job.isPersisted)
    }

    override fun schedule(jobId: Int, job: PluginTaskJob) {
        scheduler.schedule(
            JobInfo.Builder(jobId, service)
                .setPeriodic(job.intervalMs, job.intervalMs)
                .setPersisted(job.persisted)
                .setExtras(
                    PersistableBundle().apply {
                        putString(PluginTasks.EXTRA_PLUGIN, job.pluginId)
                        putString(PluginTasks.EXTRA_TASK, job.taskId)
                    },
                )
                .build(),
        )
    }

    override fun cancel(jobId: Int) {
        scheduler.cancel(jobId)
    }
}
