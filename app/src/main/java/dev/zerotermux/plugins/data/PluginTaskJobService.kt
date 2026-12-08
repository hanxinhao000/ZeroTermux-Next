package dev.zerotermux.plugins.data

import android.app.job.JobParameters
import android.app.job.JobService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * The [JobScheduler] entry point for plugin background tasks: each scheduled job names one
 * task, and [onStartJob] runs it through [PluginTasks.runTask], which itself re-checks the
 * plugin is still enabled and repair mode is off before any script executes.
 */
internal class PluginTaskJobService : JobService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onStartJob(params: JobParameters): Boolean {
        val pluginId = params.extras.getString(PluginTasks.EXTRA_PLUGIN)
        val taskId = params.extras.getString(PluginTasks.EXTRA_TASK)
        if (pluginId == null || taskId == null) {
            jobFinished(params, false)
            return false
        }
        scope.launch {
            try {
                PluginTasks.runTask(applicationContext, pluginId, taskId)
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    /** The periodic schedule survives; a stopped job does not need rescheduling. */
    override fun onStopJob(params: JobParameters): Boolean = false
}
