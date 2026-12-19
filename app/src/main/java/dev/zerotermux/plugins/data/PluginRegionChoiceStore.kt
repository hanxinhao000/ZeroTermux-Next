package dev.zerotermux.plugins.data

import dev.zerotermux.plugins.region.RegionChoices

/**
 * Where the person's region choices (plugin order, decisions between replacers) are kept
 * for [PluginRegionRegistry]. The registry reads them once when it is built and saves the
 * whole value after every change, so an implementation that writes to disk only has to
 * encode [RegionChoices]. Implementations must not call back into the registry.
 */
internal interface PluginRegionChoiceStore {
    fun load(): RegionChoices

    fun save(choices: RegionChoices)
}

/**
 * Keeps choices for the life of the process only. The registry uses it until the choices
 * get a saved form; choices then last until the app's process ends.
 */
internal class MemoryRegionChoiceStore(initial: RegionChoices = RegionChoices()) : PluginRegionChoiceStore {
    @Volatile
    private var choices: RegionChoices = initial

    override fun load(): RegionChoices = choices

    override fun save(choices: RegionChoices) {
        this.choices = choices
    }
}
