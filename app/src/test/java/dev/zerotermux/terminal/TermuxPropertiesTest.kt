package dev.zerotermux.terminal

import java.io.StringReader
import java.util.Properties
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TermuxPropertiesTest {

    private fun parse(text: String, usable: (String) -> Boolean = { true }): TermuxProperties {
        val properties = Properties().apply { load(StringReader(text)) }
        return parseTermuxProperties(properties, usable)
    }

    @Test
    fun thereAreThirtyTwoDistinctKeys() {
        assertEquals(32, TermuxPropertyKeys.all.size)
        assertEquals(32, TermuxPropertyKeys.all.toSet().size)
    }

    @Test
    fun emptyFileYieldsTheOfficialDefaults() {
        assertEquals(TermuxProperties(), parse(""))
        val p = parse("")
        assertTrue(p.explicitKeys.isEmpty())
        assertTrue(p.extraKeysTextAllCaps)
        assertTrue(p.runTermuxAmSocketServer)
        assertEquals(3, p.terminalMarginHorizontal)
        assertEquals(2000, p.terminalTranscriptRows)
        assertEquals(3, p.deleteTmpdirFilesOlderThanDaysOnExit)
        assertEquals(TERMUX_PROPERTIES_HOME, p.defaultWorkingDirectory)
        assertEquals(DEFAULT_EXTRA_KEYS, p.extraKeys)
    }

    @Test
    fun booleansAreCaseInsensitiveAndInvalidFallsBackToTheDefault() {
        val on = parse(TermuxPropertyKeys.all.filter { it in booleanKeys }.joinToString("\n") { "$it=TRUE" })
        assertTrue(on.allowExternalApps && on.fullscreen && on.extraKeysTextAllCaps && on.runTermuxAmSocketServer)
        val off = parse("extra-keys-text-all-caps=False\nrun-termux-am-socket-server=false")
        assertFalse(off.extraKeysTextAllCaps)
        assertFalse(off.runTermuxAmSocketServer)
        val bad = parse("fullscreen=yes\nextra-keys-text-all-caps=1\nallow-external-apps=")
        assertFalse(bad.fullscreen)
        assertTrue(bad.extraKeysTextAllCaps)
        assertFalse(bad.allowExternalApps)
        assertTrue("extra-keys-text-all-caps" in bad.explicitKeys)
    }

    @Test
    fun everyBooleanKeyIsReadFromItsOwnName() {
        val reads = mapOf<String, (TermuxProperties) -> Boolean>(
            "allow-external-apps" to { it.allowExternalApps },
            "disable-file-share-receiver" to { it.disableFileShareReceiver },
            "disable-file-view-receiver" to { it.disableFileViewReceiver },
            "disable-hardware-keyboard-shortcuts" to { it.disableHardwareKeyboardShortcuts },
            "disable-terminal-session-change-toast" to { it.disableTerminalSessionChangeToast },
            "enforce-char-based-input" to { it.enforceCharBasedInput },
            "hide-soft-keyboard-on-startup" to { it.hideSoftKeyboardOnStartup },
            "terminal-onclick-url-open" to { it.terminalOnclickUrlOpen },
            "ctrl-space-workaround" to { it.ctrlSpaceWorkaround },
            "fullscreen" to { it.fullscreen },
            "use-fullscreen-workaround" to { it.useFullscreenWorkaround },
        )
        for ((key, read) in reads) {
            assertFalse(key, read(parse("")))
            assertTrue(key, read(parse("$key=true")))
        }
    }

    @Test
    fun enumValuesMatchIgnoringCaseAndFallBackWhenUnknown() {
        assertEquals(TermuxBell.Beep, parse("bell-character=BEEP").bellCharacter)
        assertEquals(TermuxBell.Ignore, parse("bell-character=ignore").bellCharacter)
        assertEquals(TermuxBell.Vibrate, parse("bell-character=loud").bellCharacter)
        assertEquals(TermuxCursorStyle.Bar, parse("terminal-cursor-style=Bar").terminalCursorStyle)
        assertEquals(TermuxCursorStyle.Underline, parse("terminal-cursor-style=underline").terminalCursorStyle)
        assertEquals(TermuxCursorStyle.Block, parse("terminal-cursor-style=beam").terminalCursorStyle)
        assertEquals(TermuxBackKey.Escape, parse("back-key=escape").backKey)
        assertEquals(TermuxBackKey.Back, parse("back-key=home").backKey)
        assertEquals(TermuxNightMode.True, parse("night-mode=true").nightMode)
        assertEquals(TermuxNightMode.False, parse("night-mode=FALSE").nightMode)
        assertEquals(TermuxNightMode.System, parse("night-mode=dark").nightMode)
        assertEquals(TermuxSoftKeyboardToggle.EnableDisable, parse("soft-keyboard-toggle-behaviour=enable/disable").softKeyboardToggleBehaviour)
        assertEquals(TermuxSoftKeyboardToggle.ShowHide, parse("soft-keyboard-toggle-behaviour=toggle").softKeyboardToggleBehaviour)
        assertEquals(TermuxVolumeKeys.Volume, parse("volume-keys=volume").volumeKeys)
        assertEquals(TermuxVolumeKeys.Virtual, parse("volume-keys=off").volumeKeys)
    }

    @Test
    fun cursorBlinkRateIsZeroOrWithinTheOfficialRange() {
        assertEquals(0, parse("terminal-cursor-blink-rate=0").terminalCursorBlinkRate)
        assertEquals(100, parse("terminal-cursor-blink-rate=100").terminalCursorBlinkRate)
        assertEquals(2000, parse("terminal-cursor-blink-rate=2000").terminalCursorBlinkRate)
        assertEquals(0, parse("terminal-cursor-blink-rate=99").terminalCursorBlinkRate)
        assertEquals(0, parse("terminal-cursor-blink-rate=2001").terminalCursorBlinkRate)
        assertEquals(0, parse("terminal-cursor-blink-rate=fast").terminalCursorBlinkRate)
    }

    @Test
    fun integerKeysAcceptTheirBoundsAndRejectOutsideAndGarbage() {
        assertEquals(-1, parse("delete-tmpdir-files-older-than-x-days-on-exit=-1").deleteTmpdirFilesOlderThanDaysOnExit)
        assertEquals(100000, parse("delete-tmpdir-files-older-than-x-days-on-exit=100000").deleteTmpdirFilesOlderThanDaysOnExit)
        assertEquals(3, parse("delete-tmpdir-files-older-than-x-days-on-exit=-2").deleteTmpdirFilesOlderThanDaysOnExit)
        assertEquals(3, parse("delete-tmpdir-files-older-than-x-days-on-exit=100001").deleteTmpdirFilesOlderThanDaysOnExit)
        assertEquals(0, parse("terminal-margin-horizontal=0").terminalMarginHorizontal)
        assertEquals(100, parse("terminal-margin-horizontal=100").terminalMarginHorizontal)
        assertEquals(3, parse("terminal-margin-horizontal=101").terminalMarginHorizontal)
        assertEquals(3, parse("terminal-margin-horizontal=-1").terminalMarginHorizontal)
        assertEquals(100, parse("terminal-margin-vertical=100").terminalMarginVertical)
        assertEquals(0, parse("terminal-margin-vertical=101").terminalMarginVertical)
        assertEquals(100, parse("terminal-transcript-rows=100").terminalTranscriptRows)
        assertEquals(50000, parse("terminal-transcript-rows=50000").terminalTranscriptRows)
        assertEquals(2000, parse("terminal-transcript-rows=99").terminalTranscriptRows)
        assertEquals(2000, parse("terminal-transcript-rows=50001").terminalTranscriptRows)
        assertEquals(2000, parse("terminal-transcript-rows=many").terminalTranscriptRows)
    }

    @Test
    fun integerParsingDoesNotTrimTrailingSpace() {
        // java.util.Properties keeps trailing whitespace and Integer.parseInt rejects it.
        assertEquals(3, parse("terminal-margin-horizontal=5 ").terminalMarginHorizontal)
        assertEquals(5, parse("terminal-margin-horizontal=   5").terminalMarginHorizontal)
    }

    @Test
    fun toolbarHeightIsAFloatWithinZeroPointFourToThree() {
        assertEquals(0.4f, parse("terminal-toolbar-height=0.4").terminalToolbarHeight)
        assertEquals(3f, parse("terminal-toolbar-height=3").terminalToolbarHeight)
        assertEquals(1.5f, parse("terminal-toolbar-height=1.5").terminalToolbarHeight)
        assertEquals(1f, parse("terminal-toolbar-height=0.39").terminalToolbarHeight)
        assertEquals(1f, parse("terminal-toolbar-height=3.01").terminalToolbarHeight)
        assertEquals(1f, parse("terminal-toolbar-height=tall").terminalToolbarHeight)
        assertEquals(1f, parse("terminal-toolbar-height=NaN").terminalToolbarHeight)
    }

    @Test
    fun shortcutsNeedCtrlPlusOneCharacter() {
        val p = parse(
            "shortcut.create-session=ctrl + t\nshortcut.next-session=CTRL+2\n" +
                "shortcut.previous-session=alt+1\nshortcut.rename-session=ctrl+abc",
        )
        assertEquals('t'.code, p.shortcutCreateSession)
        assertEquals('2'.code, p.shortcutNextSession)
        assertNull(p.shortcutPreviousSession)
        assertNull(p.shortcutRenameSession)
        assertNull(parse("").shortcutCreateSession)
        assertNull(parse("shortcut.create-session=ctrl+").shortcutCreateSession)
        assertNull(parse("shortcut.create-session=t").shortcutCreateSession)
        assertNull(parse("shortcut.create-session=ctrl+a+b").shortcutCreateSession)
    }

    @Test
    fun shortcutKeepsTheFirstCharOfATwoCharInputLikeTheOfficialCheck() {
        // The official code only rejects inputs longer than two chars and returns the first one.
        assertEquals('a'.code, shortcutCodePoint("ctrl+ab"))
        assertEquals(0xD83D, shortcutCodePoint("ctrl+\uD83D\uDE00"))
        // A leading low surrogate must be followed by a non-high char to be combined.
        assertNull(shortcutCodePoint("ctrl+\uDE00"))
        assertNull(shortcutCodePoint("ctrl+\uDE00\uD83D"))
    }

    @Test
    fun defaultWorkingDirectoryFallsBackWhenNotUsable() {
        assertEquals("/sdcard", parse("default-working-directory=/sdcard").defaultWorkingDirectory)
        assertEquals(
            TERMUX_PROPERTIES_HOME,
            parse("default-working-directory=/nope", usable = { false }).defaultWorkingDirectory,
        )
        assertEquals(TERMUX_PROPERTIES_HOME, parse("default-working-directory=").defaultWorkingDirectory)
    }

    @Test
    fun extraKeysAndStyleKeepTheRawTextAndDefaultWhenEmpty() {
        assertEquals("[['ESC']]", parse("extra-keys=[['ESC']]").extraKeys)
        assertEquals(DEFAULT_EXTRA_KEYS, parse("extra-keys=").extraKeys)
        assertEquals("arrows-all", parse("extra-keys-style=arrows-all").extraKeysStyle)
        assertEquals("default", parse("extra-keys-style=").extraKeysStyle)
    }

    @Test
    fun multilineExtraKeysUseThePropertiesContinuation() {
        val p = parse("extra-keys = [['ESC','TAB'], \\\n  ['CTRL','ALT']]")
        assertEquals("[['ESC','TAB'], ['CTRL','ALT']]", p.extraKeys)
    }

    @Test
    fun deprecatedBlackUiBecomesNightModeOnlyWhenUnset() {
        assertEquals(TermuxNightMode.True, parse("use-black-ui=true").nightMode)
        assertEquals(TermuxNightMode.False, parse("use-black-ui=false").nightMode)
        assertEquals(TermuxNightMode.System, parse("use-black-ui=maybe").nightMode)
        assertEquals(TermuxNightMode.False, parse("use-black-ui=true\nnight-mode=false").nightMode)
        assertTrue("night-mode" in parse("use-black-ui=true").explicitKeys)
        assertFalse("night-mode" in parse("use-black-ui=maybe").explicitKeys)
    }

    @Test
    fun explicitKeysListOnlyWhatTheFileDefinedAndIgnoreUnknownKeys() {
        val p = parse("fullscreen=false\nunknown-key=1\nterminal-margin-vertical=999")
        assertEquals(setOf("fullscreen", "terminal-margin-vertical"), p.explicitKeys)
        assertEquals(0, p.terminalMarginVertical)
    }

    @Test
    fun commentsAndSeparatorsFollowThePropertiesFormat() {
        val p = parse("# fullscreen=true\n! volume-keys=volume\nbell-character : beep\nback-key\tescape")
        assertFalse(p.fullscreen)
        assertEquals(TermuxVolumeKeys.Virtual, p.volumeKeys)
        assertEquals(TermuxBell.Beep, p.bellCharacter)
        assertEquals(TermuxBackKey.Escape, p.backKey)
    }

    private val booleanKeys = setOf(
        "allow-external-apps", "disable-file-share-receiver", "disable-file-view-receiver",
        "disable-hardware-keyboard-shortcuts", "disable-terminal-session-change-toast",
        "enforce-char-based-input", "extra-keys-text-all-caps", "hide-soft-keyboard-on-startup",
        "run-termux-am-socket-server", "terminal-onclick-url-open", "ctrl-space-workaround",
        "fullscreen", "use-fullscreen-workaround",
    )
}
