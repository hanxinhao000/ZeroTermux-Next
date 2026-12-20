package dev.zerotermux.terminal.data

import org.junit.Assert.assertEquals
import org.junit.Test

class SessionAccessProtocolTest {

    @Test
    fun aNormalSizePassesThrough() {
        assertEquals(80 to 24, SessionAccessProtocol.clampSize(80, 24))
    }

    @Test
    fun aZeroOrNegativeSizeBecomesTheSmallestUsableOne() {
        assertEquals(4 to 2, SessionAccessProtocol.clampSize(0, 0))
        assertEquals(4 to 2, SessionAccessProtocol.clampSize(-5, -1))
    }

    @Test
    fun anOversizedRequestIsCappedBelowWhatAPtyHolds() {
        assertEquals(1000 to 1000, SessionAccessProtocol.clampSize(70_000, Int.MAX_VALUE))
    }

    @Test
    fun theMessageNumbersStayTheOnesThePluginRepeats() {
        // Plugins built earlier keep working only while these never change.
        assertEquals(listOf(1, 2, 3, 101, 102, 103), listOf(
            SessionAccessProtocol.MSG_OPEN, SessionAccessProtocol.MSG_RESIZE, SessionAccessProtocol.MSG_CLOSE,
            SessionAccessProtocol.MSG_OPENED, SessionAccessProtocol.MSG_FAILED, SessionAccessProtocol.MSG_EXITED,
        ))
        assertEquals("dev.zerotermux.permission.PLUGIN_SESSIONS", SessionAccessProtocol.PERMISSION)
    }
}
