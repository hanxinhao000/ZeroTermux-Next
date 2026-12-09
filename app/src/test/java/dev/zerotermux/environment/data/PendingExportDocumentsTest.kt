package dev.zerotermux.environment.data

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The pending-export record: entries are added and removed atomically, and the sweep only
 * forgets documents its remover confirmed gone — anything still present stays recorded for
 * the next launch, including documents tracked while the sweep itself was running.
 */
class PendingExportDocumentsTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var filesDir: File

    @Before
    fun setUp() {
        filesDir = temporaryFolder.newFolder("files")
    }

    private fun recordFile() = File(filesDir, "pending-export-documents")

    @Test
    fun recordAndForgetRoundTrip() {
        assertTrue(PendingExportDocuments.record(filesDir, "content://a/1"))
        assertTrue(PendingExportDocuments.record(filesDir, "content://a/2"))
        assertTrue(PendingExportDocuments.forget(filesDir, "content://a/1"))
        assertEquals(setOf("content://a/2"), PendingExportDocuments.read(filesDir))
        // Forgetting the last entry removes the record file entirely.
        assertTrue(PendingExportDocuments.forget(filesDir, "content://a/2"))
        assertFalse(recordFile().exists())
    }

    @Test
    fun forgetOfAnUntrackedUriReportsFalse() {
        assertTrue(PendingExportDocuments.record(filesDir, "content://a/1"))
        assertFalse(PendingExportDocuments.forget(filesDir, "content://a/9"))
        assertEquals(setOf("content://a/1"), PendingExportDocuments.read(filesDir))
        assertFalse(PendingExportDocuments.forget(filesDir, "content://a/9"))
    }

    @Test
    fun sweepForgetsOnlyWhatTheRemoverConfirmsGone() {
        PendingExportDocuments.record(filesDir, "content://a/gone")
        PendingExportDocuments.record(filesDir, "content://a/kept")
        PendingExportDocuments.record(filesDir, "content://a/stuck")
        PendingExportDocuments.sweep(filesDir) { uri ->
            uri != "content://a/stuck"
        }
        assertEquals(
            setOf("content://a/stuck"),
            PendingExportDocuments.read(filesDir),
        )
        // A remover that throws counts as "still there": the entry is retried next launch.
        PendingExportDocuments.sweep(filesDir) { throw IllegalStateException("provider gone") }
        assertEquals(
            setOf("content://a/stuck"),
            PendingExportDocuments.read(filesDir),
        )
    }

    @Test
    fun sweepKeepsURIsTrackedWhileItRan() {
        PendingExportDocuments.record(filesDir, "content://a/orphan")
        PendingExportDocuments.sweep(filesDir) { uri ->
            // A second export starts mid-sweep: its document must survive the rewrite.
            if (uri == "content://a/orphan") {
                PendingExportDocuments.record(filesDir, "content://a/new")
            }
            true
        }
        assertEquals(setOf("content://a/new"), PendingExportDocuments.read(filesDir))
    }

    @Test
    fun sweepOnAnEmptyRecordIsANoOp() {
        PendingExportDocuments.sweep(filesDir) { error("must not be called") }
        assertFalse(recordFile().exists())
    }
}
