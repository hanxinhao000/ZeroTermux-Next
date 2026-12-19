package dev.zerotermux.plugins.data

import android.content.Context
import dev.zerotermux.environment.profileFor
import dev.zerotermux.plugins.entry.PluginEntryPlan
import dev.zerotermux.plugins.entry.PluginHomeEntry
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * The home-page view of plugin entry points: the stored home keys resolved against
 * live plugin, environment and profile state, in the user's order. Entries whose
 * target no longer resolves stay in the list carrying their
 * [dev.zerotermux.plugins.entry.PluginEntryResolution.Invalid] reason so the page can
 * show why instead of silently dropping the row.
 *
 * [ensureStarted] runs once per process (MainActivity calls it); [entries] stays empty
 * until then. The interface collects [entries] and renders each row — tapping a ready
 * row launches through the same dispatch a pinned shortcut takes.
 */
internal object PluginEntryHome {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val started = AtomicBoolean(false)

    private val _entries = MutableStateFlow<List<PluginHomeEntry>>(emptyList())
    val entries: StateFlow<List<PluginHomeEntry>> = _entries.asStateFlow()

    fun ensureStarted(context: Context) {
        if (!started.compareAndSet(false, true)) return
        val app = context.applicationContext
        PluginEntryStore.init(app)
        scope.launch {
            // Rows planned from the empty list before the first scan would show every
            // home entry as missing for the first frames of a cold start.
            PluginHosts.store(app).awaitLoaded()
            combine(
                PluginEntryStore.home,
                PluginEntrySupport.pluginsFlow(app),
                PluginEntrySupport.environmentFlow(app),
                PluginEntrySupport.profilesFlow(app),
                PluginEntrySupport.repairingFlow(app),
            ) { keys, plugins, environments, profiles, repairing ->
                PluginEntryPlan.homeEntries(
                    keys = keys,
                    plugins = plugins,
                    environments = environments,
                    repairMode = repairing,
                    canHostScripts = { PluginEntrySupport.canHostScripts(app, it) },
                    profileFor = { profiles.profileFor(it) },
                )
            }.collect { _entries.value = it }
        }
    }
}
