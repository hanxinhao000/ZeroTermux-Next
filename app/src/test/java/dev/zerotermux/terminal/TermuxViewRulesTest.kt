package dev.zerotermux.terminal

import dev.zerotermux.runtime.TermuxBell
import dev.zerotermux.runtime.TermuxCursorStyle
import dev.zerotermux.runtime.TermuxNightMode
import dev.zerotermux.runtime.TermuxProperties
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    private fun written(vararg keys: String, build: TermuxProperties.() -> TermuxProperties = { this }) =
        TermuxProperties().build().copy(explicitKeys = keys.toSet())

    @Test
    fun marginsAxisFollowTheFileOnlyForTheKeyItWrites() {
        val horizontalOnly = written("terminal-margin-horizontal") { copy(terminalMarginHorizontal = 20) }
        assertEquals(20.dp to 4.dp, TermuxViewRules.margins(horizontalOnly, 4.dp))
        val verticalOnly = written("terminal-margin-vertical") { copy(terminalMarginVertical = 9) }
        assertEquals(4.dp to 9.dp, TermuxViewRules.margins(verticalOnly, 4.dp))
        assertEquals(4.dp to 4.dp, TermuxViewRules.margins(defaults, 4.dp))
        assertEquals(4.dp to 4.dp, TermuxViewRules.margins(null, 4.dp))
        val zero = written("terminal-margin-horizontal", "terminal-margin-vertical") {
            copy(terminalMarginHorizontal = 0, terminalMarginVertical = 0)
        }
        assertEquals(0.dp to 0.dp, TermuxViewRules.margins(zero, 4.dp))
    }

    @Test
    fun blinkRateOfTheFileDecidesBlinkingAndTheInterval() {
        val slow = written("terminal-cursor-blink-rate") { copy(terminalCursorBlinkRate = 1200) }
        assertTrue(TermuxViewRules.blinks(slow, appBlink = false))
        assertEquals(1200L, TermuxViewRules.blinkIntervalMs(slow, 500L))
        val off = written("terminal-cursor-blink-rate") { copy(terminalCursorBlinkRate = 0) }
        assertFalse(TermuxViewRules.blinks(off, appBlink = true))
        assertEquals(500L, TermuxViewRules.blinkIntervalMs(off, 500L))
    }

    @Test
    fun blinkingKeepsTheAppSettingWhenTheFileIsSilent() {
        assertTrue(TermuxViewRules.blinks(defaults, appBlink = true))
        assertFalse(TermuxViewRules.blinks(null, appBlink = false))
        assertEquals(500L, TermuxViewRules.blinkIntervalMs(defaults, 500L))
    }

    @Test
    fun scrollbackFollowsTheFileOnlyWhenWritten() {
        val file = written("terminal-transcript-rows") { copy(terminalTranscriptRows = 100) }
        assertEquals(100, TermuxViewRules.scrollback(file, 5000))
        assertEquals(5000, TermuxViewRules.scrollback(defaults, 5000))
        assertEquals(5000, TermuxViewRules.scrollback(null, 5000))
    }

    @Test
    fun linkTapKeepsOpeningUnlessTheFileSwitchesItOff() {
        assertTrue(TermuxViewRules.linkTapOpens(null))
        assertTrue(TermuxViewRules.linkTapOpens(defaults))
        assertFalse(TermuxViewRules.linkTapOpens(written("terminal-onclick-url-open")))
        assertTrue(TermuxViewRules.linkTapOpens(written("terminal-onclick-url-open") { copy(terminalOnclickUrlOpen = true) }))
    }

    @Test
    fun fullscreenFollowsTheFile() {
        assertFalse(TermuxViewRules.fullscreen(null))
        assertFalse(TermuxViewRules.fullscreen(defaults))
        assertTrue(TermuxViewRules.fullscreen(TermuxProperties(fullscreen = true)))
    }

    @Test
    fun forcedDarkIsSetOnlyByAWrittenNightMode() {
        assertNull(TermuxViewRules.forcedDark(null))
        assertNull(TermuxViewRules.forcedDark(defaults))
        assertEquals(true, TermuxViewRules.forcedDark(written("night-mode") { copy(nightMode = TermuxNightMode.True) }))
        assertEquals(false, TermuxViewRules.forcedDark(written("night-mode") { copy(nightMode = TermuxNightMode.False) }))
        assertNull(TermuxViewRules.forcedDark(written("night-mode") { copy(nightMode = TermuxNightMode.System) }))
        assertNull(TermuxViewRules.forcedDark(TermuxProperties(nightMode = TermuxNightMode.True)))
    }

    @Test
    fun cursorStyleSequenceHasTheSixDecscusrValues() {
        fun text(style: TermuxCursorStyle, blink: Boolean) = String(TermuxViewRules.cursorStyleSequence(style, blink))
        assertEquals("\u001b[1 q", text(TermuxCursorStyle.Block, true))
        assertEquals("\u001b[2 q", text(TermuxCursorStyle.Block, false))
        assertEquals("\u001b[3 q", text(TermuxCursorStyle.Underline, true))
        assertEquals("\u001b[4 q", text(TermuxCursorStyle.Underline, false))
        assertEquals("\u001b[5 q", text(TermuxCursorStyle.Bar, true))
        assertEquals("\u001b[6 q", text(TermuxCursorStyle.Bar, false))
    }

    @Test
    fun cursorStyleIsTheFilesOnlyWhenWritten() {
        assertNull(TermuxViewRules.cursorStyle(null))
        assertNull(TermuxViewRules.cursorStyle(defaults))
        val bar = written("terminal-cursor-style") { copy(terminalCursorStyle = TermuxCursorStyle.Bar) }
        assertEquals(TermuxCursorStyle.Bar, TermuxViewRules.cursorStyle(bar))
    }

    @Test
    fun bellEffectIsTheFilesWhenWrittenElseTheAppHaptic() {
        val beep = written("bell-character") { copy(bellCharacter = TermuxBell.Beep) }
        assertEquals(TermuxViewRules.BellEffect.Beep, TermuxViewRules.bellEffect(beep, appHaptic = false))
        val vibrate = written("bell-character") { copy(bellCharacter = TermuxBell.Vibrate) }
        assertEquals(TermuxViewRules.BellEffect.Vibrate, TermuxViewRules.bellEffect(vibrate, appHaptic = false))
        val ignore = written("bell-character") { copy(bellCharacter = TermuxBell.Ignore) }
        assertEquals(TermuxViewRules.BellEffect.None, TermuxViewRules.bellEffect(ignore, appHaptic = true))
        assertEquals(TermuxViewRules.BellEffect.Haptic, TermuxViewRules.bellEffect(defaults, appHaptic = true))
        assertEquals(TermuxViewRules.BellEffect.None, TermuxViewRules.bellEffect(null, appHaptic = false))
    }
}
