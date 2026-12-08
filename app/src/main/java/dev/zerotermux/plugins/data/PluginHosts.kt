package dev.zerotermux.plugins.data

import android.content.Context
import dev.zerotermux.common.RepairMode

/**
 * The process-wide [PluginStore] the parts of the app outside the view model share: the
 * environment backend resolving plugin runtimes and the background-task scheduler. It
 * always reads real plugins — example installs are a market-page concern — and honours
 * [RepairMode.requested] captured when the store is first built, the same flag the view
 * model's store gets.
 */
internal object PluginHosts {
    @Volatile
    private var store: PluginStore? = null

    fun store(context: Context): PluginStore = store ?: synchronized(this) {
        store ?: PluginStore(
            context.applicationContext,
            showExamples = false,
            repairMode = RepairMode.requested,
        ).also { store = it }
    }
}
