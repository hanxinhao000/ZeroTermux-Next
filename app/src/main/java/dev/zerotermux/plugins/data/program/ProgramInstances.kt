package dev.zerotermux.plugins.data.program

import dev.zerotermux.plugins.ProgramActivation
import dev.zerotermux.plugins.ProgramEnd
import dev.zerotermux.plugins.ProgramKey
import dev.zerotermux.plugins.ProgramLimits
import dev.zerotermux.plugins.ProgramStartReason
import dev.zerotermux.plugins.ProgramState
import dev.zerotermux.plugins.ProgramUnavailableReason
import dev.zerotermux.plugins.data.PluginRegionRegistry
import dev.zerotermux.plugins.region.RegionCatalog
import dev.zerotermux.plugins.region.RegionContracts
import dev.zerotermux.plugins.region.RegionId
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Every program instance, one per plugin and environment, and the events that start or
 * stop them: environment lifecycle, plugin changes, repair mode, exports and the app
 * moving to the background (protocol 3 spec 3.2, 3.6, 3.7). The callers of those events
 * are the owners of the facts; this class only decides what each means for programs.
 */
internal class ProgramInstances(
    private val scope: CoroutineScope,
    private val launcher: ProgramLauncher,
    private val registry: PluginRegionRegistry,
    private val api: ProgramApi,
    private val conditions: ProgramConditions,
    private val limits: ProgramLimits = ProgramLimits(),
    private val catalog: RegionCatalog = RegionContracts.catalog,
    private val listener: ProgramRunListener = ProgramRunListener {},
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val instances = ConcurrentHashMap<ProgramKey, ProgramInstance>()

    @Volatile
    private var foreground = true
    private var backgroundJob: Job? = null

    private val tracked = ConcurrentHashMap<ProgramKey, Job>()
    private val stateMap = MutableStateFlow<Map<ProgramKey, ProgramState>>(emptyMap())

    /** The state of every instance created so far, for the detail page. */
    val states: StateFlow<Map<ProgramKey, ProgramState>> = stateMap.asStateFlow()

    fun instance(key: ProgramKey): ProgramInstance =
        instances.getOrPut(key) {
            ProgramInstance(key, scope, launcher, registry, api, limits, catalog, ::blocker, ::scriptRegion, listener, clock)
                .also { created -> track(created) }
        }

    private fun track(instance: ProgramInstance) {
        tracked.computeIfAbsent(instance.key) {
            scope.launch { instance.state.collect { state -> stateMap.update { it + (instance.key to state) } } }
        }
    }

    private fun scriptRegion(key: ProgramKey, region: RegionId) = conditions.isScriptRegion(key.pluginId, region)

    private fun blocker(key: ProgramKey): ProgramUnavailableReason? =
        conditions.blocker(key) ?: if (!foreground && !conditions.declaresBackground(key.pluginId)) {
            ProgramUnavailableReason.Background
        } else {
            null
        }

    /** [environmentId] is running: starts the programs that activate on it. */
    suspend fun onEnvironmentStarted(environmentId: Long) {
        val specs = conditions.programs(environmentId)
            .filter { ProgramActivation.EnvironmentStarted in it.activations }
        coroutineScope {
            for (spec in specs) {
                launch { instance(ProgramKey(spec.pluginId, environmentId)).ensureRunning(ProgramStartReason.EnvironmentStarted) }
            }
        }
    }

    /**
     * A call in [region] is about to run in [environmentId]: starts [pluginId]'s program if
     * it activates on the region, waiting at most [budgetMs] for the handshake. Anything
     * short of ready comes back as not ready so the chain skips the link.
     */
    suspend fun ensureForRegion(pluginId: String, environmentId: Long, region: RegionId, budgetMs: Long): ProgramStart {
        val activates = conditions.programs(environmentId)
            .firstOrNull { it.pluginId == pluginId }
            ?.activations?.contains(ProgramActivation.Region(region)) == true
        val instance = instance(ProgramKey(pluginId, environmentId))
        if (!activates) {
            return if (instance.state.value == ProgramState.Running) ProgramStart.Ready else ProgramStart.NotReady
        }
        return withTimeoutOrNull(budgetMs) { instance.ensureRunning(ProgramStartReason.Region(region)) }
            ?: ProgramStart.NotReady
    }

    /** The environment's stop chain finished: shut its programs down before the environment stops. */
    suspend fun beforeEnvironmentStop(environmentId: Long) = stopAll { it.environmentId == environmentId }

    /** An export began: nothing of the environment may keep running. */
    suspend fun onExportBegan(environmentId: Long) {
        stopAll { it.environmentId == environmentId }
        refreshAvailability()
    }

    /** The export ended: instances held back by it may run again. */
    fun onExportEnded() = refreshAvailability()

    /** The environment was deleted; its instances end and are forgotten. */
    suspend fun onEnvironmentDeleted(environmentId: Long) {
        stopAll { it.environmentId == environmentId }
        for (key in instances.keys.filter { it.environmentId == environmentId }) {
            instances.remove(key)
            tracked.remove(key)?.cancel()
            stateMap.update { it - key }
        }
    }

    /** The plugin was disabled, uninstalled, updated or lost an environment: stop and clear pauses. */
    suspend fun onPluginChanged(pluginId: String) {
        coroutineScope {
            instances.filterKeys { it.pluginId == pluginId }.values.forEach { launch { it.reset() } }
        }
        refreshAvailability()
    }

    /** Repair mode turned on or off; on, nothing runs. */
    suspend fun onRepairModeChanged(on: Boolean) {
        if (on) stopAll { true }
        refreshAvailability()
    }

    /** The app moved between foreground and background; programs without `background` stop after a grace. */
    fun setForeground(value: Boolean) {
        foreground = value
        synchronized(this) {
            backgroundJob?.cancel()
            backgroundJob = null
            if (!value) {
                backgroundJob = scope.launch {
                    delay(limits.backgroundGraceMs)
                    stopAll(ProgramEnd.Background) { !conditions.declaresBackground(it.pluginId) }
                    refreshAvailability()
                }
            } else {
                refreshAvailability()
            }
        }
    }

    private fun refreshAvailability() = instances.values.forEach { it.refreshAvailability() }

    private suspend fun stopAll(end: ProgramEnd = ProgramEnd.Stopped, selected: (ProgramKey) -> Boolean) {
        coroutineScope {
            instances.filterKeys(selected).values.forEach { launch { it.stop(end) } }
        }
    }
}
