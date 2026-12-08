package dev.zerotermux.plugins

/**
 * Where the download-site catalog stands for the plugin market, mirroring
 * `catalog.CatalogState` without making the plugins feature depend on the catalog package.
 * The app layer maps one onto the other.
 */
internal sealed interface PluginCatalogState {
    data object Loading : PluginCatalogState

    /** [cachedAt] is the on-device cache's write time in epoch millis; null means just fetched. */
    data class Ready(val cachedAt: Long?) : PluginCatalogState

    /** Every site failed and no verified cache exists. */
    data object Unreachable : PluginCatalogState

    /** The build configured no download sites; only the local install entry shows. */
    data object Unconfigured : PluginCatalogState
}
