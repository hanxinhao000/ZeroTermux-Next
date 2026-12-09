package dev.zerotermux.environment.data

import dev.zerotermux.environment.ManifestExport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The export result is handed to the details page exactly once: [ManifestExportResults.publish]
 * stores it until [ManifestExportResults.consume] clears it, so a page entered afterwards
 * collects null and never replays the confirmation.
 */
class ManifestExportResultsTest {

    @Test
    fun resultWaitsUntilConsumed() {
        val results = ManifestExportResults()
        assertNull(results.result.value)
        results.publish(7L, ManifestExport.Outcome.Exported)
        assertEquals(ManifestExport(7L, ManifestExport.Outcome.Exported), results.result.value)
        results.consume()
        assertNull(results.result.value)
    }

    @Test
    fun eachExportIsShownOnce() {
        val results = ManifestExportResults()
        results.publish(7L, ManifestExport.Outcome.Exported)
        assertEquals(ManifestExport.Outcome.Exported, results.result.value?.outcome)
        results.consume()
        results.publish(7L, ManifestExport.Outcome.Cancelled)
        assertEquals(ManifestExport.Outcome.Cancelled, results.result.value?.outcome)
        results.consume()
        assertNull(results.result.value)
    }

    @Test
    fun aLatePageSeesNothingAfterConsume() {
        val results = ManifestExportResults()
        results.publish(3L, ManifestExport.Outcome.Exported)
        results.consume()
        // A page entering now collects the current value: null, not the finished export.
        assertNull(results.result.value)
    }
}
