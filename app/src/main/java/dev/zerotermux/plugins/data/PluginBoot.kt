package dev.zerotermux.plugins.data

import dev.zerotermux.plugins.region.RegionCallOrigin
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.util.Log
import dev.zerotermux.common.RepairMode
import dev.zerotermux.environment.data.EnvironmentListing
import dev.zerotermux.plugins.PluginCallResult
import dev.zerotermux.plugins.PluginCapability
import dev.zerotermux.plugins.PluginKind
import dev.zerotermux.plugins.ScriptFailureKind
import dev.zerotermux.plugins.entry.PluginBootEntry
import dev.zerotermux.plugins.entry.PluginBootOutcome
import dev.zerotermux.plugins.entry.PluginBootPhase
import dev.zerotermux.plugins.entry.PluginBootResult
import dev.zerotermux.plugins.entry.PluginEntryInvalidReason
import dev.zerotermux.plugins.entry.PluginEntryLaunch
import dev.zerotermux.plugins.entry.PluginEntryPlan
import dev.zerotermux.plugins.entry.PluginEntryResolution
import dev.zerotermux.plugins.entry.PluginEntryTarget
import dev.zerotermux.plugins.runs.PluginRunOutcome
import dev.zerotermux.plugins.runs.PluginRunRecord
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The `onBoot` side of plugin entry points: after `BOOT_COMPLETED` the receiver
 * schedules one job, and [runAll] works through the enabled boot targets sequentially —
 * each environment is started first ([PluginEntryRunner.awaitRunning]), then the script
 * runs as a bounded `task.run` call. Only targets whose plugin declares the `background`
 * capability get this far ([PluginEntryPlan.bootDue]); repair mode and a disabled or
 * uninstalled plugin skip their targets, and the whole pass aborts if repair mode
 * switches on mid-run.
 *
 * Every finished run becomes a [PluginBootResult] on [results] (newest first, capped)
 * and a [PluginRunRecord] in [PluginRunRecords] — the same on-device run records task
 * and action runs land in, keyed by plugin id. Boot records carry no request or
 * response bodies: [PluginCallResult] does not expose them, so the store is built with
 * body recording off.
 */
internal object PluginBoot {

    private const val TAG = "PluginBoot"
    private const val JOB_ID = 30_042

    /** Per-script bound; boot work is background, so it gets the task budget, not a UI one. */
    private const val BOOT_SCRIPT_TIMEOUT_MS = 5 * 60_000L

    /** How many finished runs [results] keeps for inspection. */
    private const val MAX_RESULTS = 100

    private val runLock = Mutex()
    private val passInFlight = AtomicBoolean(false)

    @Volatile
    private var runtime: PluginRuntime? = null

    private fun pluginRuntime(context: Context): PluginRuntime =
        runtime ?: synchronized(this) {
            runtime ?: PluginRuntime(context.applicationContext).also { runtime = it }
        }

    @Volatile
    private var records: PluginRunRecords? = null

    private fun runRecords(context: Context): PluginRunRecords =
        records ?: synchronized(this) {
            records ?: PluginRunRecords(context.applicationContext, recordBodies = false)
                .also { records = it }
        }

    private val _results = MutableStateFlow<List<PluginBootResult>>(emptyList())

    /** Finished boot runs, newest first; the live mirror of what [PluginRunRecords] keeps. */
    val results: StateFlow<List<PluginBootResult>> = _results.asStateFlow()

    /** Schedules the boot pass; called by the BOOT_COMPLETED receiver. Idempotent per boot. */
    fun schedule(context: Context) {
        val app = context.applicationContext
        val scheduler = app.getSystemService(JobScheduler::class.java) ?: return
        scheduler.schedule(
            JobInfo.Builder(JOB_ID, ComponentName(app, PluginBootJobService::class.java)).build(),
        )
    }

    /**
     * Runs every due boot target once, in key order. Serialized through [runLock] so a
     * job redelivery cannot overlap a pass already in flight.
     */
    internal suspend fun runAll(context: Context) {
        if (RepairMode.requested || !passInFlight.compareAndSet(false, true)) return
        try {
            val app = context.applicationContext
            PluginEntryStore.init(app)
            // At boot the receiver starts the process and this job follows within moments,
            // while the plugin list is still empty: planning before the store's first scan
            // finished ran no target at all.
            PluginHosts.store(app).awaitLoaded()
            val entries = PluginEntryPlan.bootDue(
                bootKeys = PluginEntryStore.bootEnabled.value,
                plugins = PluginEntrySupport.plugins(app),
                environments = PluginEntrySupport.environments(app),
                repairMode = RepairMode.requested,
                canHostScripts = { PluginEntrySupport.canHostScripts(app, it) },
                profileFor = { PluginEntrySupport.profileFor(app, it) },
            )
            for (entry in entries) {
                if (RepairMode.requested) return
                runOne(app, entry)
            }
        } finally {
            passInFlight.set(false)
        }
    }

    /**
     * Runs one boot target immediately, outside the scheduled pass — an entry point
     * dispatching a stored Boot target. The same gates as [PluginEntryPlan.bootDue]
     * apply: repair mode and a plugin without the `background` capability skip it.
     */
    internal suspend fun runEntry(context: Context, target: PluginEntryTarget.Boot) {
        if (RepairMode.requested) return
        val resolution = PluginEntrySupport.resolve(context, target)
        val launch = (resolution as? PluginEntryResolution.Ready)?.launch
            as? PluginEntryLaunch.Boot ?: return
        if (PluginCapability.Background !in launch.plugin.manifest.capabilities) return
        runOne(context.applicationContext, PluginBootEntry(target, launch))
    }

    /** One boot target end to end: resolve fresh, start the environment, run the script. */
    private suspend fun runOne(app: Context, entry: PluginBootEntry) = runLock.withLock {
        val startedAt = System.currentTimeMillis()
        val nanoStart = System.nanoTime()

        fun result(
            outcome: PluginBootOutcome,
            phase: PluginBootPhase?,
            reason: PluginEntryInvalidReason? = null,
            failureKind: ScriptFailureKind? = null,
            message: String? = null,
        ) = PluginBootResult(
            target = entry.target,
            outcome = outcome,
            phase = phase,
            reason = reason,
            failureKind = failureKind,
            message = message,
            startedAt = startedAt,
            durationMs = (System.nanoTime() - nanoStart) / 1_000_000,
        )

        val finished = try {
            // State may have moved between filtering and running; resolve again.
            val resolution = PluginEntrySupport.resolve(app, entry.target)
            val launch = (resolution as? PluginEntryResolution.Ready)?.launch
            if (launch !is PluginEntryLaunch.Boot) {
                result(
                    PluginBootOutcome.Failed, PluginBootPhase.Check,
                    (resolution as? PluginEntryResolution.Invalid)?.reason,
                )
            } else {
                val backend = EnvironmentListing.backend(app)
                when (
                    val awaited = PluginEntryRunner.awaitRunning(
                        backend.snapshot, { id -> backend.start(id, RegionCallOrigin.Plugin) }, launch.environment.id,
                    )
                ) {
                    is PluginEntryRunner.AwaitResult.Running -> {
                        val environment = awaited.environment
                        val profile = PluginEntrySupport.profileFor(app, environment)
                        when (
                            val call = pluginRuntime(app).call(
                                launch.plugin, environment, profile,
                                PluginKind.TaskRun, launch.script,
                                timeoutMs = BOOT_SCRIPT_TIMEOUT_MS,
                            )
                        ) {
                            PluginCallResult.Unsupported ->
                                result(PluginBootOutcome.Failed, PluginBootPhase.RunScript)
                            is PluginCallResult.Failed ->
                                result(
                                    PluginBootOutcome.Failed, PluginBootPhase.RunScript,
                                    failureKind = call.kind, message = call.message,
                                )
                            is PluginCallResult.Responded ->
                                if (call.response.ok) {
                                    result(PluginBootOutcome.Succeeded, null)
                                } else {
                                    result(
                                        PluginBootOutcome.Failed, PluginBootPhase.RunScript,
                                        message = call.response.error ?: call.response.message,
                                    )
                                }
                        }
                    }
                    PluginEntryRunner.AwaitResult.Missing ->
                        result(
                            PluginBootOutcome.Failed, PluginBootPhase.Check,
                            reason = PluginEntryInvalidReason.EnvironmentMissing,
                        )
                    else ->
                        result(PluginBootOutcome.Failed, PluginBootPhase.StartEnvironment)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "boot run crashed for ${entry.target.key}", e)
            result(PluginBootOutcome.Failed, PluginBootPhase.RunScript)
        }
        _results.value = (listOf(finished) + _results.value).take(MAX_RESULTS)
        // The contribution id the boot target names doubles as the run record's
        // contributionId — the same name actions and panels record under.
        runRecords(app).append(
            PluginRunRecord(
                pluginId = finished.target.pluginId,
                kind = PluginKind.TaskRun,
                contributionId = entry.target.contributionId,
                environmentId = finished.target.environmentId,
                startedAt = finished.startedAt,
                durationMs = finished.durationMs,
                outcome = when (finished.outcome) {
                    PluginBootOutcome.Succeeded -> PluginRunOutcome.Succeeded
                    PluginBootOutcome.Failed -> PluginRunOutcome.Failed
                },
                failureKind = finished.failureKind,
                error = finished.message,
            ),
        )
    }
}
