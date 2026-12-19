package dev.zerotermux.plugins.data

import android.content.Context
import android.util.Log
import dev.zerotermux.BuildConfig
import dev.zerotermux.common.RepairMode
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.data.ExportGate
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.PluginCapability
import dev.zerotermux.plugins.ProgramActivation
import dev.zerotermux.plugins.ProgramKey
import dev.zerotermux.plugins.ProgramLimits
import dev.zerotermux.plugins.ProgramSpec
import dev.zerotermux.plugins.ProgramUnavailableReason
import dev.zerotermux.plugins.SCRIPT_HOST_RUNTIMES
import dev.zerotermux.plugins.data.program.ProgramApi
import dev.zerotermux.plugins.data.program.ProgramCall
import dev.zerotermux.plugins.data.program.ProgramConditions
import dev.zerotermux.plugins.data.program.ProgramInstances
import dev.zerotermux.plugins.data.program.ProgramLedger
import dev.zerotermux.plugins.data.program.ProgramStart
import dev.zerotermux.plugins.data.program.RuntimeProgramLauncher
import dev.zerotermux.plugins.data.rpc.RpcResult
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.region.StreamBudgets
import dev.zerotermux.plugins.runs.HookSkipReason
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * The schema 3 plugin programs of the app (protocol 3, section 3) and how the region chains
 * reach them: one [registry] that both the programs' registrations and the environment and
 * session chains use, the [instances] that run the programs, the [links] the chains call
 * through, and the session [streams]. The environment backend owns the only one, because the
 * environments it lists decide where a program may run.
 *
 * One-shot schema 3 scripts are not started from here yet, so script links are skipped as
 * unavailable, as they were before programs ran at all.
 */
internal class PluginPrograms(
    app: Context,
    private val plugins: () -> List<InstalledPlugin>,
    private val environments: () -> List<LinuxEnvironment>,
    profileOf: (LinuxEnvironment) -> RuntimeProfile?,
    val budgets: StreamBudgets = StreamBudgets(),
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val limits = ProgramLimits()

    val registry = PluginRegionRegistry(
        choiceStore = FileRegionChoiceStore(File(app.filesDir, FileRegionChoiceStore.FILE_NAME)),
    )

    private val ledger = ProgramLedger(File(app.filesDir, LEDGER_FILE)).also { ledger ->
        // Whatever a dead app process left running in an environment ends before anything new starts.
        scope.launch { ledger.killLeftovers() }
    }

    val instances = ProgramInstances(
        scope = scope,
        launcher = RuntimeProgramLauncher(
            runtime = PluginRuntime(app),
            scope = scope,
            plugins = plugins,
            environments = environments,
            profileOf = profileOf,
            scriptOf = { it.manifest.contributions.program?.script },
            registry = registry,
            ledger = ledger,
            limits = limits,
            hostVersionCode = BuildConfig.VERSION_CODE,
            hostVersionName = BuildConfig.VERSION_NAME,
            streamLinkBudgetMs = budgets.linkMs,
        ),
        registry = registry,
        api = object : ProgramApi {},
        conditions = Conditions(),
        limits = limits,
    )

    val links: RegionLinkRunner = ProgramLinks()

    val streams = PluginSessionStreams(
        registry = registry,
        links = { links },
        plugins = plugins,
        budgets = budgets,
        log = if (BuildConfig.DEBUG_TOOLS) { line -> Log.d(STREAM_LOG_TAG, line) } else null,
    )

    /** The programs that activate on [region] in [environmentId] (`region:` activation). */
    private fun activating(region: RegionId, environmentId: Long): List<ProgramSpec> =
        Conditions().programs(environmentId).filter { ProgramActivation.Region(region) in it.activations }

    /**
     * Starts the programs that activate on any of [regions] in [environmentId], waiting at
     * most [budgetMs] for their handshakes: a session about to open brings up the programs
     * that rewrite or observe its streams, so their links are in place before its first byte.
     */
    suspend fun activate(regions: Collection<RegionId>, environmentId: Long, budgetMs: Long) {
        val specs = regions.flatMap { region -> activating(region, environmentId).map { it to region } }
        if (specs.isEmpty()) return
        withTimeoutOrNull(budgetMs) {
            coroutineScope {
                for ((spec, region) in specs.distinctBy { it.first.pluginId }) {
                    launch { instances.ensureForRegion(spec.pluginId, environmentId, region, budgetMs) }
                }
            }
        }
    }

    private inner class ProgramLinks : RegionLinkRunner {
        override val runsScripts: Boolean get() = false

        override suspend fun prepare(pluginId: String, environmentId: Long, region: RegionId, budgetMs: Long): HookSkipReason? =
            when (val start = instances.ensureForRegion(pluginId, environmentId, region, budgetMs)) {
                ProgramStart.Ready -> null
                ProgramStart.NotReady -> HookSkipReason.NotReady
                ProgramStart.Paused -> HookSkipReason.Paused
                is ProgramStart.Unavailable ->
                    if (start.reason == ProgramUnavailableReason.Background) HookSkipReason.Background else HookSkipReason.Unavailable
                ProgramStart.Failed -> HookSkipReason.Unavailable
            }

        override suspend fun invoke(pluginId: String, environmentId: Long, params: JSONObject): RpcResult =
            when (val call = instances.instance(ProgramKey(pluginId, environmentId)).call("hook/invoke", params, timeoutMs = null)) {
                is ProgramCall.Answered -> call.result
                // The program stopped between the chain's resolving and this call.
                is ProgramCall.NotStarted -> RpcResult.Closed
            }

        override suspend fun runScript(
            plugin: InstalledPlugin,
            environment: LinuxEnvironment,
            script: String,
            method: String,
            params: JSONObject,
        ): RpcResult = error("one-shot schema 3 scripts are not run yet; runsScripts is false")

        override suspend fun activate(region: RegionId, environmentId: Long, budgetMs: Long) =
            activate(listOf(region), environmentId, budgetMs)

        override fun notify(pluginId: String, environmentId: Long, method: String, params: JSONObject): Boolean =
            instances.instance(ProgramKey(pluginId, environmentId)).notify(method, params)
    }

    private inner class Conditions : ProgramConditions {
        override fun blocker(key: ProgramKey): ProgramUnavailableReason? {
            if (RepairMode.requested) return ProgramUnavailableReason.RepairMode
            val plugin = plugins().firstOrNull { it.id == key.pluginId }
            if (plugin == null || !plugin.enabled) return ProgramUnavailableReason.Disabled
            if (plugin.manifest.contributions.program == null) return ProgramUnavailableReason.MissingCommand
            val environment = environments().firstOrNull { it.id == key.environmentId }
                ?: return ProgramUnavailableReason.NotApplicable
            if (!plugin.appliesTo(environment)) return ProgramUnavailableReason.NotApplicable
            if (environment.runtime !in SCRIPT_HOST_RUNTIMES) return ProgramUnavailableReason.EnvironmentUnsupported
            if (ExportGate.exporting(environment.id)) return ProgramUnavailableReason.Exporting
            return null
        }

        override fun programs(environmentId: Long): List<ProgramSpec> {
            val environment = environments().firstOrNull { it.id == environmentId } ?: return emptyList()
            return plugins().mapNotNull { plugin ->
                val program = plugin.manifest.contributions.program ?: return@mapNotNull null
                if (!plugin.enabled || !plugin.appliesTo(environment)) return@mapNotNull null
                ProgramSpec(
                    pluginId = plugin.id,
                    background = PluginCapability.Background in plugin.manifest.capabilities,
                    activations = program.activation.mapNotNull(::activation),
                )
            }
        }

        override fun declaresBackground(pluginId: String): Boolean =
            plugins().firstOrNull { it.id == pluginId }?.manifest?.capabilities?.contains(PluginCapability.Background) == true
    }

    private companion object {
        const val LEDGER_FILE = "plugin-program-ledger.txt"
        const val STREAM_LOG_TAG = "ZtStreamLinks"

        /** The manifest's activation words; the parser already refused anything else. */
        fun activation(word: String): ProgramActivation? = when {
            word == "environment.started" -> ProgramActivation.EnvironmentStarted
            word.startsWith("region:") -> RegionId.parse(word.removePrefix("region:"))?.let(ProgramActivation::Region)
            else -> null
        }
    }
}
