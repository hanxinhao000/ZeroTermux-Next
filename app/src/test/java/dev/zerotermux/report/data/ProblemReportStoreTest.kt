package dev.zerotermux.report.data

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProblemReportStoreTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun store() = ProblemReportStore(File(temporaryFolder.root, "problem-reports"))

    @Test
    fun `pending is null until a report is saved`() {
        assertNull(store().pending())
    }

    @Test
    fun `save then pending returns the same json`() {
        val store = store()
        val json = """{"format":"zerotermux-problem-report","schema":1}"""
        store.save(json)
        assertEquals(json, store.pending())
    }

    @Test
    fun `clear removes the pending report`() {
        val store = store()
        store.save("{}")
        store.clear()
        assertNull(store().pending())
    }

    @Test
    fun `a blank file reads as absent`() {
        val dir = File(temporaryFolder.root, "problem-reports")
        dir.mkdirs()
        File(dir, "pending.json").writeText("   \n")
        assertNull(ProblemReportStore(dir).pending())
    }

    @Test
    fun `save survives a second report replacing the first`() {
        val store = store()
        store.save("""{"schema":1}""")
        store.save("""{"schema":2}""")
        assertEquals("""{"schema":2}""", store.pending())
    }
}
