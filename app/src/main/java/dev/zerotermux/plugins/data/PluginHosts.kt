package dev.zerotermux.plugins.data

import android.content.Context
import dev.zerotermux.BuildConfig
import dev.zerotermux.common.RepairMode
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.plugins.data.program.PluginPrograms
import dev.zerotermux.plugins.host.PluginHostUi
import java.io.File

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

    @Volatile
    private var regions: PluginRegionRegistry? = null

    @Volatile
    private var breaker: PluginRegionBreaker? = null

    /**
     * The marks of the latest region calls, shared by the chains that write them and the
     * pages that label results with them.
     */
    val callMarks: PluginCallMarks = PluginCallMarks()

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

    /** The one breaker the executor trips and the detail page reads, so both see the same suspensions. */
    fun regionBreaker(filesDir: File): PluginRegionBreaker = breaker ?: synchronized(this) {
        breaker ?: PluginRegionBreaker(
            file = File(filesDir, PluginRegionBreaker.FILE_NAME),
            traces = PluginHookTraces(File(filesDir, PLUGIN_HOOK_TRACES_DIR))::record,
        ).also { breaker = it }
    }

    /** The one registry the call chains read and the order and replacer pages write, so a choice takes effect at once. */
    fun regionRegistry(filesDir: File): PluginRegionRegistry = regions ?: synchronized(this) {
        regions ?: PluginRegionRegistry(
            choiceStore = FileRegionChoiceStore(File(filesDir, FileRegionChoiceStore.FILE_NAME)),
        ).also { regions = it }
    }
}
