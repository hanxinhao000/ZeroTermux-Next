package io.zerotermux.next.catalog

/**
 * Where the download-site catalog stands for the creation page's "Download a distribution"
 * list. Kept at the package root so the UI can render every state without touching data/.
 */
internal sealed interface CatalogState {
    data object Loading : CatalogState

    /** [cachedAt] is the on-device cache's write time in epoch millis; null means just fetched. */
    data class Ready(val catalog: Catalog, val cachedAt: Long?) : CatalogState

    /** Every site failed and no verified cache exists. */
    data object Unreachable : CatalogState

    /** The build configured no download sites; the UI hides the download entry entirely. */
    data object Unconfigured : CatalogState
}
