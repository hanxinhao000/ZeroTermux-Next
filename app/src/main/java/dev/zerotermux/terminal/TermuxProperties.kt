package dev.zerotermux.terminal

/**
 * The 32 keys of Termux's `termux.properties`, as the official `TermuxPropertyConstants`
 * (termux-app e61a5be) defines them, with the value the app derives for each one.
 *
 * Every field already holds the effective value: a key that is absent, unparsable or out of
 * range reads as its default, exactly like `TermuxSharedProperties`. [explicitKeys] records
 * which keys the file really set, because the terminal settings only yield to the file for
 * those (doc/runtime.md, "Termux properties").
 *
 * This type is pure data on purpose: the screens that consume it sit in the terminal package
 * root and may not reach into `data/`; reading the file is `terminal/data/TermuxPropertiesFile`.
 */
data class TermuxProperties(
    val allowExternalApps: Boolean = false,
    val disableFileShareReceiver: Boolean = false,
    val disableFileViewReceiver: Boolean = false,
    val disableHardwareKeyboardShortcuts: Boolean = false,
    val disableTerminalSessionChangeToast: Boolean = false,
    val enforceCharBasedInput: Boolean = false,
    val extraKeysTextAllCaps: Boolean = true,
    val hideSoftKeyboardOnStartup: Boolean = false,
    val runTermuxAmSocketServer: Boolean = true,
    val terminalOnclickUrlOpen: Boolean = false,
    val ctrlSpaceWorkaround: Boolean = false,
    val fullscreen: Boolean = false,
    val useFullscreenWorkaround: Boolean = false,
    val bellCharacter: TermuxBell = TermuxBell.Vibrate,
    /** Milliseconds; 0 turns blinking off, otherwise 100 to 2000. */
    val terminalCursorBlinkRate: Int = 0,
    val terminalCursorStyle: TermuxCursorStyle = TermuxCursorStyle.Block,
    /**
     * Days, -1 to 100000. The official service treats every value above zero as zero (clears
     * all) and a negative one as "never clean"; the raw number is kept so callers apply that.
     */
    val deleteTmpdirFilesOlderThanDaysOnExit: Int = 3,
    /** Dp, 0 to 100. */
    val terminalMarginHorizontal: Int = 3,
    /** Dp, 0 to 100. */
    val terminalMarginVertical: Int = 0,
    /** Scrollback rows, 100 to 50000. */
    val terminalTranscriptRows: Int = 2000,
    /** Multiplier of the extra-keys strip height, 0.4 to 3. */
    val terminalToolbarHeight: Float = 1f,
    /** The code point after `Ctrl+` of each shortcut; null when unset or malformed. */
    val shortcutCreateSession: Int? = null,
    val shortcutNextSession: Int? = null,
    val shortcutPreviousSession: Int? = null,
    val shortcutRenameSession: Int? = null,
    val backKey: TermuxBackKey = TermuxBackKey.Back,
    /** A guest path; falls back to the Termux home when unset, missing, not a directory or unreadable. */
    val defaultWorkingDirectory: String = TERMUX_PROPERTIES_HOME,
    /** The raw `extra-keys` text (JSON-like, parsed by the extra-keys component); never empty. */
    val extraKeys: String = DEFAULT_EXTRA_KEYS,
    /** The raw `extra-keys-style` name; never empty, unknown names are the extra-keys component's to reject. */
    val extraKeysStyle: String = "default",
    val nightMode: TermuxNightMode = TermuxNightMode.System,
    val softKeyboardToggleBehaviour: TermuxSoftKeyboardToggle = TermuxSoftKeyboardToggle.ShowHide,
    val volumeKeys: TermuxVolumeKeys = TermuxVolumeKeys.Virtual,
    /** The keys the file defined with a non-null value, by file key name; empty with no file. */
    val explicitKeys: Set<String> = emptySet(),
    /** Guest-relative path of the file that was read, or null when no file exists. */
    val sourcePath: String? = null,
)

enum class TermuxBell(val value: String) { Vibrate("vibrate"), Beep("beep"), Ignore("ignore") }

enum class TermuxCursorStyle(val value: String) { Block("block"), Underline("underline"), Bar("bar") }

enum class TermuxBackKey(val value: String) { Back("back"), Escape("escape") }

enum class TermuxNightMode(val value: String) { True("true"), False("false"), System("system") }

enum class TermuxSoftKeyboardToggle(val value: String) {
    ShowHide("show/hide"),
    EnableDisable("enable/disable"),
}

enum class TermuxVolumeKeys(val value: String) { Virtual("virtual"), Volume("volume") }

/** The Termux home inside the guest, the official `default-working-directory` default. */
const val TERMUX_PROPERTIES_HOME = "/data/data/com.termux/files/home"

/** The official two-row default of `extra-keys`. */
const val DEFAULT_EXTRA_KEYS =
    "[['ESC','/',{key: '-', popup: '|'},'HOME','UP','END','PGUP'], ['TAB','CTRL','ALT','LEFT','DOWN','RIGHT','PGDN']]"

/** File key names, the single list the parser, the tests and the explicit-key set share. */
object TermuxPropertyKeys {
    const val ALLOW_EXTERNAL_APPS = "allow-external-apps"
    const val DISABLE_FILE_SHARE_RECEIVER = "disable-file-share-receiver"
    const val DISABLE_FILE_VIEW_RECEIVER = "disable-file-view-receiver"
    const val DISABLE_HARDWARE_KEYBOARD_SHORTCUTS = "disable-hardware-keyboard-shortcuts"
    const val DISABLE_TERMINAL_SESSION_CHANGE_TOAST = "disable-terminal-session-change-toast"
    const val ENFORCE_CHAR_BASED_INPUT = "enforce-char-based-input"
    const val EXTRA_KEYS_TEXT_ALL_CAPS = "extra-keys-text-all-caps"
    const val HIDE_SOFT_KEYBOARD_ON_STARTUP = "hide-soft-keyboard-on-startup"
    const val RUN_TERMUX_AM_SOCKET_SERVER = "run-termux-am-socket-server"
    const val TERMINAL_ONCLICK_URL_OPEN = "terminal-onclick-url-open"
    const val CTRL_SPACE_WORKAROUND = "ctrl-space-workaround"
    const val FULLSCREEN = "fullscreen"
    const val USE_FULLSCREEN_WORKAROUND = "use-fullscreen-workaround"
    const val BELL_CHARACTER = "bell-character"
    const val TERMINAL_CURSOR_BLINK_RATE = "terminal-cursor-blink-rate"
    const val TERMINAL_CURSOR_STYLE = "terminal-cursor-style"
    const val DELETE_TMPDIR_FILES_OLDER_THAN_X_DAYS_ON_EXIT = "delete-tmpdir-files-older-than-x-days-on-exit"
    const val TERMINAL_MARGIN_HORIZONTAL = "terminal-margin-horizontal"
    const val TERMINAL_MARGIN_VERTICAL = "terminal-margin-vertical"
    const val TERMINAL_TRANSCRIPT_ROWS = "terminal-transcript-rows"
    const val TERMINAL_TOOLBAR_HEIGHT = "terminal-toolbar-height"
    const val SHORTCUT_CREATE_SESSION = "shortcut.create-session"
    const val SHORTCUT_NEXT_SESSION = "shortcut.next-session"
    const val SHORTCUT_PREVIOUS_SESSION = "shortcut.previous-session"
    const val SHORTCUT_RENAME_SESSION = "shortcut.rename-session"
    const val BACK_KEY = "back-key"
    const val DEFAULT_WORKING_DIRECTORY = "default-working-directory"
    const val EXTRA_KEYS = "extra-keys"
    const val EXTRA_KEYS_STYLE = "extra-keys-style"
    const val NIGHT_MODE = "night-mode"
    const val SOFT_KEYBOARD_TOGGLE_BEHAVIOUR = "soft-keyboard-toggle-behaviour"
    const val VOLUME_KEYS = "volume-keys"

    /** All 32 keys, in the order of the official `TERMUX_APP_PROPERTIES_LIST` grouping. */
    val all: List<String> = listOf(
        DISABLE_FILE_SHARE_RECEIVER, DISABLE_FILE_VIEW_RECEIVER, DISABLE_HARDWARE_KEYBOARD_SHORTCUTS,
        DISABLE_TERMINAL_SESSION_CHANGE_TOAST, ENFORCE_CHAR_BASED_INPUT, EXTRA_KEYS_TEXT_ALL_CAPS,
        HIDE_SOFT_KEYBOARD_ON_STARTUP, RUN_TERMUX_AM_SOCKET_SERVER, TERMINAL_ONCLICK_URL_OPEN,
        CTRL_SPACE_WORKAROUND, FULLSCREEN, USE_FULLSCREEN_WORKAROUND, ALLOW_EXTERNAL_APPS,
        BELL_CHARACTER, DELETE_TMPDIR_FILES_OLDER_THAN_X_DAYS_ON_EXIT, TERMINAL_CURSOR_BLINK_RATE,
        TERMINAL_CURSOR_STYLE, TERMINAL_MARGIN_HORIZONTAL, TERMINAL_MARGIN_VERTICAL,
        TERMINAL_TRANSCRIPT_ROWS, TERMINAL_TOOLBAR_HEIGHT, SHORTCUT_CREATE_SESSION,
        SHORTCUT_NEXT_SESSION, SHORTCUT_PREVIOUS_SESSION, SHORTCUT_RENAME_SESSION, BACK_KEY,
        DEFAULT_WORKING_DIRECTORY, EXTRA_KEYS, EXTRA_KEYS_STYLE, NIGHT_MODE,
        SOFT_KEYBOARD_TOGGLE_BEHAVIOUR, VOLUME_KEYS,
    )
}
