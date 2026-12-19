package dev.zerotermux.plugins.data

import android.content.Context
import dev.zerotermux.BuildConfig
import dev.zerotermux.common.RepairMode
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.plugins.data.program.PluginPrograms
import dev.zerotermux.plugins.host.PluginHostUi

/**
 * The process-wide [PluginStore] the parts of the app outside the view model share: the
 * environment backend resolving plugin runtimes and the background-task scheduler. It
 * honours [RepairMode.requested] captured when the store is first built, the same flag the
 * view model's store gets.
 */
internal object PluginHosts {
    @Volatile
    private var store: PluginStore? = null

    @Volatile
    private var records: PluginRunRecords? = null

    @Volatile
    private var traces: PluginHookTraces? = null

    /** App-wired secret storage shared by all [PluginRuntime] instances and [PluginStore]. */
    @Volatile
    var secrets: PluginSecrets? = null

    /** App-wired host UI bridge shared by all [PluginRuntime] instances. */
    @Volatile
    var hostUi: PluginHostUi? = null

    /** App-wired profile lookup shared by [PluginRuntime] inter-plugin call forwarders. */
    @Volatile
    var profileProvider: (LinuxEnvironment) -> RuntimeProfile? = { null }

    /** The program host's export entry, shared by every [PluginRuntime] so any caller reaches a program-served export. */
    @Volatile
    var programExports: ProgramExports? = null

    /** The program host the environment backend started; null until the backend exists. */
    @Volatile
    var programs: PluginPrograms? = null

    /** Every plugin's declared and registered part in every region; the program host and the executors share it. */
    val regionRegistry = PluginRegionRegistry()

    fun store(context: Context): PluginStore = store ?: synchronized(this) {
        store ?: PluginStore(
            context.applicationContext,
            repairMode = RepairMode.requested,
        ).also { store = it }
    }

    fun runRecords(context: Context): PluginRunRecords = records ?: synchronized(this) {
        records ?: PluginRunRecords(
            context.applicationContext,
            recordBodies = BuildConfig.DEBUG_TOOLS,
        ).also { records = it }
    }

    /** One trace store for the app, so the call history page reads what the call chain wrote. */
    fun hookTraces(context: Context): PluginHookTraces = traces ?: synchronized(this) {
        traces ?: PluginHookTraces(context.applicationContext).also { traces = it }
    }
}
