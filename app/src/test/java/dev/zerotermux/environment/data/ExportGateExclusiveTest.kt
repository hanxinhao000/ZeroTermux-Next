package dev.zerotermux.environment.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The full data package holds the whole environment list still; nesting and release must balance. */
class ExportGateExclusiveTest {
    @Test
    fun `a structural change is refused only while an exclusive hold exists`() {
        assertFalse(ExportGate.exclusive)
        ExportGate.requireIdle()
        ExportGate.beginExclusive()
        try {
            assertTrue(ExportGate.exclusive)
            try {
                ExportGate.requireIdle()
                fail("a package run is in progress")
            } catch (_: IllegalStateException) {
            }
        } finally {
            ExportGate.endExclusive()
        }
        assertFalse(ExportGate.exclusive)
        ExportGate.requireIdle()
    }

    @Test
    fun `two overlapping holds need two releases`() {
        ExportGate.beginExclusive()
        ExportGate.beginExclusive()
        ExportGate.endExclusive()
        assertTrue(ExportGate.exclusive)
        ExportGate.endExclusive()
        assertFalse(ExportGate.exclusive)
    }
}
