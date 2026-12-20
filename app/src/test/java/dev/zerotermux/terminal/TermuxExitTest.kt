package dev.zerotermux.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TermuxExitTest {

    @Test
    fun aCleanExitHasNoDetail() {
        assertEquals("\r\n[Process completed - press Enter]", termuxExitBanner(0, null))
    }

    @Test
    fun aNonZeroExitNamesTheCode() {
        assertEquals("\r\n[Process completed (code 1) - press Enter]", termuxExitBanner(1, null))
        assertEquals("\r\n[Process completed (code 130) - press Enter]", termuxExitBanner(130, null))
        assertEquals("\r\n[Process completed (code 255) - press Enter]", termuxExitBanner(255, null))
    }

    @Test
    fun aSignalDeathNamesTheSignalNotTheCode() {
        assertEquals("\r\n[Process completed (signal 9) - press Enter]", termuxExitBanner(137, 9))
        assertEquals("\r\n[Process completed (signal 2) - press Enter]", termuxExitBanner(0, 2))
    }

    @Test
    fun onlyStatusZeroAndOneThirtyCloseTheSession() {
        assertTrue(termuxClosesOnExit(0, null))
        assertTrue(termuxClosesOnExit(130, null))
        assertFalse(termuxClosesOnExit(1, null))
        assertFalse(termuxClosesOnExit(2, null))
        assertFalse(termuxClosesOnExit(129, null))
        assertFalse(termuxClosesOnExit(255, null))
    }

    @Test
    fun aSignalDeathNeverClosesTheSession() {
        // Official's status for a killed process is negative, so 0 and 130 can not match.
        assertFalse(termuxClosesOnExit(0, 2))
        assertFalse(termuxClosesOnExit(130, 2))
        assertFalse(termuxClosesOnExit(0, 15))
    }

    @Test
    fun theEighthSessionIsTheLast() {
        assertTrue(termuxMaySpawnSession(0))
        assertTrue(termuxMaySpawnSession(7))
        assertFalse(termuxMaySpawnSession(8))
        assertFalse(termuxMaySpawnSession(9))
        assertEquals(8, TERMUX_MAX_SESSIONS)
    }
}
