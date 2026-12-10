package dev.zerotermux.plugins

import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeProfile
import kotlinx.coroutines.flow.StateFlow

/** One contributed service as the interface lists it: which plugin and contribution it is, plus the key its live state is stored under. */
internal data class PluginServiceEntry(
    val key: PluginServiceKey,
    val plugin: InstalledPlugin,
    val service: ServiceContribution,
)

/** A plugin + contribution pair before keys are assigned, like [InfoRowSpec]. */
internal data class PluginServiceSpec(
    val plugin: InstalledPlugin,
    val service: ServiceContribution,
)

/** The enabled plugins' services whose script contributions apply to [environment] on a script-hosting runtime. */
internal fun List<InstalledPlugin>.serviceSpecsFor(
    environment: LinuxEnvironment,
    profile: RuntimeProfile?,
): List<PluginServiceSpec> =
    filter {
        it.enabled && it.appliesTo(environment) &&
            it.manifest.scriptsApplyTo(environment, profile) &&
            environment.runtime in SCRIPT_HOST_RUNTIMES
    }
        .flatMap { plugin -> plugin.manifest.contributions.services.map { PluginServiceSpec(plugin, it) } }

/** Identifies one service of one environment: environment id + plugin id + contribution id. */
internal data class PluginServiceKey(
    val environmentId: Long,
    val pluginId: String,
    val serviceId: String,
)

/** What the interface shows for one service; environments and keys without an entry read as [NotRunning]. */
internal sealed interface PluginServiceState {
    /** The service is not running — never started, stopped, or its process exited cleanly. */
    data object NotRunning : PluginServiceState

    /** `service.start` is still answering or the process is coming up. */
    data object Starting : PluginServiceState

    /** The service answered and its process is alive; [status] and [open] are the latest event values. */
    data class Running(val status: String?, val open: String?) : PluginServiceState

    /** The start failed, the script refused, or the process exited non-zero. */
    data class Failed(val error: String?, val exitCode: Int? = null) : PluginServiceState
}

/**
 * Plugin-contributed services hosted by the environment backend (doc/plugins.md,
 * Services): live states plus the per-service and per-environment controls. The
 * environment details page lists [servicesFor], draws [states] and calls [stop] /
 * [restart]; an `open` link arrives on `PluginOpens.requests` for the interface to
 * confirm and open instead.
 */
internal interface PluginServices {
    val states: StateFlow<Map<PluginServiceKey, PluginServiceState>>

    /** The services contributed to [environment], in manifest order. */
    fun servicesFor(environment: LinuxEnvironment): List<PluginServiceEntry>

    /** Stops one service: `service.stop` runs, then its process tree ends. */
    suspend fun stop(key: PluginServiceKey)

    /** Stops then starts one service again while its environment keeps running. */
    suspend fun restart(key: PluginServiceKey)

    /** The environment is stopping: every service of it gets `service.stop`, then its tree ends. */
    suspend fun stopEnvironment(environment: LinuxEnvironment)
}
