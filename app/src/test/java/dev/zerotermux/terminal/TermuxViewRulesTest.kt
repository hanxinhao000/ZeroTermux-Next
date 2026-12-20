package dev.zerotermux.terminal

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TermuxViewRulesTest {

    private val defaults = TermuxProperties()

    @Test
    fun bellRingsWhenNeverRungAndAfterTheMinimumInterval() {
        assertTrue(TermuxViewRules.bellRings(null, 0L))
        assertTrue(TermuxViewRules.bellRings(1000L, 1150L))
        assertTrue(TermuxViewRules.bellRings(1000L, 1500L))
    }

    @Test
    fun bellWithinTheIntervalIsDropped() {
        assertFalse(TermuxViewRules.bellRings(1000L, 1149L))
        assertFalse(TermuxViewRules.bellRings(1000L, 1000L))
    }

    @Test
    fun vibrationAndIntervalMatchTermuxAppMaster() {
        assertEquals(50L, TermuxViewRules.BELL_VIBRATE_MS)
        assertEquals(150L, TermuxViewRules.BELL_MIN_INTERVAL_MS)
    }

    @Test
    fun zeroBlinkRateTurnsBlinkingOff() {
        assertFalse(TermuxViewRules.cursorBlinks(0))
        assertTrue(TermuxViewRules.cursorBlinks(100))
        assertTrue(TermuxViewRules.cursorBlinks(2000))
        assertEquals(500L, TermuxViewRules.cursorBlinkPhaseMs(500))
    }

    @Test
    fun marginsAreSplitIntoHorizontalAndVertical() {
        assertEquals(3.dp, TermuxViewRules.horizontalMargin(defaults))
        assertEquals(0.dp, TermuxViewRules.verticalMargin(defaults))
        val custom = TermuxProperties(terminalMarginHorizontal = 10, terminalMarginVertical = 7)
        assertEquals(10.dp, TermuxViewRules.horizontalMargin(custom))
        assertEquals(7.dp, TermuxViewRules.verticalMargin(custom))
    }

    @Test
    fun marginBoundsFromTheParserAreKept() {
        assertEquals(0.dp, TermuxViewRules.horizontalMargin(TermuxProperties(terminalMarginHorizontal = 0)))
        assertEquals(100.dp, TermuxViewRules.verticalMargin(TermuxProperties(terminalMarginVertical = 100)))
    }

    @Test
    fun transcriptRowsBecomeTheScrollback() {
        assertEquals(2000, TermuxViewRules.scrollbackLines(defaults))
        assertEquals(50000, TermuxViewRules.scrollbackLines(TermuxProperties(terminalTranscriptRows = 50000)))
    }

    @Test
    fun nightModeForcesOrFollowsTheSystem() {
        assertTrue(TermuxViewRules.nightDark(TermuxProperties(nightMode = TermuxNightMode.True), systemDark = false))
        assertFalse(TermuxViewRules.nightDark(TermuxProperties(nightMode = TermuxNightMode.False), systemDark = true))
        assertTrue(TermuxViewRules.nightDark(TermuxProperties(nightMode = TermuxNightMode.System), systemDark = true))
        assertFalse(TermuxViewRules.nightDark(defaults, systemDark = false))
    }

    @Test
    fun urlTapIsOffByDefault() {
        assertFalse(TermuxViewRules.opensUrlOnTap(defaults))
        assertTrue(TermuxViewRules.opensUrlOnTap(TermuxProperties(terminalOnclickUrlOpen = true)))
    }

    @Test
    fun sessionToastFollowsTheDisableKey() {
        assertTrue(TermuxViewRules.showsSessionChangeToast(defaults))
        assertFalse(TermuxViewRules.showsSessionChangeToast(TermuxProperties(disableTerminalSessionChangeToast = true)))
    }

    @Test
    fun fileValueOverridesTheAppOnlyWhenTheKeyIsWritten() {
        val written = TermuxProperties(explicitKeys = setOf("terminal-transcript-rows"))
        assertEquals(500, TermuxViewRules.effective(written, "terminal-transcript-rows", 500, 2000))
        assertEquals(2000, TermuxViewRules.effective(defaults, "terminal-transcript-rows", 500, 2000))
    }
}
