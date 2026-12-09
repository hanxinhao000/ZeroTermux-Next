package dev.zerotermux.environment.data

import dev.zerotermux.environment.ManifestExport
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The details page's single-manifest export result, keyed by environment id. The page
 * collects [result] and calls [consume] once the outcome has been shown; the slot then
 * reads null, so leaving and re-entering the page never replays a finished export.
 */
internal class ManifestExportResults {
    private val _result = MutableStateFlow<ManifestExport?>(null)

    /** The pending result; null until an export finishes and again after [consume]. */
    val result: StateFlow<ManifestExport?> = _result

    /** Stores the outcome of a finished export, replacing any result not yet consumed. */
    fun publish(environmentId: Long, outcome: ManifestExport.Outcome) {
        _result.value = ManifestExport(environmentId, outcome)
    }

    /** The page took the result; it must not be shown again. */
    fun consume() {
        _result.value = null
    }
}
