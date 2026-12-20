package dev.zerotermux.runtime

/**
 * The 32 keys of Termux's `termux.properties`, as the official `TermuxPropertyConstants`
 * (termux-app e61a5be) defines them, with the value the app derives for each one.
 *
 * Every field already holds the effective value: a key that is absent, unparsable or out of
 * range reads as its default, exactly like `TermuxSharedProperties`. [explicitKeys] records
 * which keys the file really set, because the terminal settings only yield to the file for
 * those (doc/runtime.md, "Termux properties").
 *
 * This type is pure data on purpose: the screens that consume it may not reach into `data/`;
 * reading the file is `runtime/data/TermuxPropertiesFile`. It lives in `runtime`, the lowest package
 * that `terminal`, `files` and `environment` may all depend on.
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

/**
 * Derives the effective [TermuxProperties] from a loaded `termux.properties`, with the
 * official rules of `TermuxSharedProperties`/`SharedProperties`: booleans and enum names match
 * case-insensitively and anything else is the default; integers go through `Integer.parseInt`
 * (no trimming) and fall back to the default when unparsable or out of range; the deprecated
 * `use-black-ui` becomes `night-mode` only when that key is unset.
 *
 * [directoryUsable] answers whether a guest path is an existing, readable directory; it is a
 * parameter because only the caller knows how a guest path maps onto the host.
 */
fun parseTermuxProperties(
    properties: java.util.Properties,
    directoryUsable: (String) -> Boolean,
    sourcePath: String? = null,
): TermuxProperties {
    fun raw(key: String): String? = properties.getProperty(key)
    fun bool(key: String, default: Boolean): Boolean = when (raw(key)?.lowercase()) {
        "true" -> true
        "false" -> false
        else -> default
    }
    fun int(key: String, default: Int, min: Int, max: Int): Int {
        val value = raw(key)?.toIntOrNull() ?: default
        return if (value < min || value > max) default else value
    }
    fun <T> named(key: String, entries: List<T>, name: (T) -> String, default: T): T {
        val value = raw(key)?.lowercase() ?: return default
        return entries.firstOrNull { name(it) == value } ?: default
    }
    val nightRaw = raw(TermuxPropertyKeys.NIGHT_MODE) ?: raw(LEGACY_BLACK_UI)?.lowercase()?.let {
        when (it) {
            "true" -> TermuxNightMode.True.value
            "false" -> TermuxNightMode.False.value
            else -> null
        }
    }
    val nightMode = nightRaw?.lowercase()?.let { v -> TermuxNightMode.entries.firstOrNull { it.value == v } }
        ?: TermuxNightMode.System
    val toolbar = raw(TermuxPropertyKeys.TERMINAL_TOOLBAR_HEIGHT)?.toFloatOrNull() ?: 1f
    val workDir = raw(TermuxPropertyKeys.DEFAULT_WORKING_DIRECTORY)
        ?.takeIf { it.isNotEmpty() && directoryUsable(it) } ?: TERMUX_PROPERTIES_HOME
    val explicit = TermuxPropertyKeys.all.filter { properties.getProperty(it) != null }.toMutableSet()
    // A converted use-black-ui counts as the file setting night-mode.
    if (raw(TermuxPropertyKeys.NIGHT_MODE) == null && nightRaw != null) {
        explicit += TermuxPropertyKeys.NIGHT_MODE
    }
    return TermuxProperties(
        allowExternalApps = bool(TermuxPropertyKeys.ALLOW_EXTERNAL_APPS, false),
        disableFileShareReceiver = bool(TermuxPropertyKeys.DISABLE_FILE_SHARE_RECEIVER, false),
        disableFileViewReceiver = bool(TermuxPropertyKeys.DISABLE_FILE_VIEW_RECEIVER, false),
        disableHardwareKeyboardShortcuts = bool(TermuxPropertyKeys.DISABLE_HARDWARE_KEYBOARD_SHORTCUTS, false),
        disableTerminalSessionChangeToast = bool(TermuxPropertyKeys.DISABLE_TERMINAL_SESSION_CHANGE_TOAST, false),
        enforceCharBasedInput = bool(TermuxPropertyKeys.ENFORCE_CHAR_BASED_INPUT, false),
        extraKeysTextAllCaps = bool(TermuxPropertyKeys.EXTRA_KEYS_TEXT_ALL_CAPS, true),
        hideSoftKeyboardOnStartup = bool(TermuxPropertyKeys.HIDE_SOFT_KEYBOARD_ON_STARTUP, false),
        runTermuxAmSocketServer = bool(TermuxPropertyKeys.RUN_TERMUX_AM_SOCKET_SERVER, true),
        terminalOnclickUrlOpen = bool(TermuxPropertyKeys.TERMINAL_ONCLICK_URL_OPEN, false),
        ctrlSpaceWorkaround = bool(TermuxPropertyKeys.CTRL_SPACE_WORKAROUND, false),
        fullscreen = bool(TermuxPropertyKeys.FULLSCREEN, false),
        useFullscreenWorkaround = bool(TermuxPropertyKeys.USE_FULLSCREEN_WORKAROUND, false),
        bellCharacter = named(TermuxPropertyKeys.BELL_CHARACTER, TermuxBell.entries, { it.value }, TermuxBell.Vibrate),
        terminalCursorBlinkRate = int(TermuxPropertyKeys.TERMINAL_CURSOR_BLINK_RATE, 0, 100, 2000),
        terminalCursorStyle = named(
            TermuxPropertyKeys.TERMINAL_CURSOR_STYLE, TermuxCursorStyle.entries, { it.value }, TermuxCursorStyle.Block,
        ),
        deleteTmpdirFilesOlderThanDaysOnExit =
            int(TermuxPropertyKeys.DELETE_TMPDIR_FILES_OLDER_THAN_X_DAYS_ON_EXIT, 3, -1, 100000),
        terminalMarginHorizontal = int(TermuxPropertyKeys.TERMINAL_MARGIN_HORIZONTAL, 3, 0, 100),
        terminalMarginVertical = int(TermuxPropertyKeys.TERMINAL_MARGIN_VERTICAL, 0, 0, 100),
        terminalTranscriptRows = int(TermuxPropertyKeys.TERMINAL_TRANSCRIPT_ROWS, 2000, 100, 50000),
        terminalToolbarHeight = if (toolbar < 0.4f || toolbar > 3f || toolbar.isNaN()) 1f else toolbar,
        shortcutCreateSession = shortcutCodePoint(raw(TermuxPropertyKeys.SHORTCUT_CREATE_SESSION)),
        shortcutNextSession = shortcutCodePoint(raw(TermuxPropertyKeys.SHORTCUT_NEXT_SESSION)),
        shortcutPreviousSession = shortcutCodePoint(raw(TermuxPropertyKeys.SHORTCUT_PREVIOUS_SESSION)),
        shortcutRenameSession = shortcutCodePoint(raw(TermuxPropertyKeys.SHORTCUT_RENAME_SESSION)),
        backKey = named(TermuxPropertyKeys.BACK_KEY, TermuxBackKey.entries, { it.value }, TermuxBackKey.Back),
        defaultWorkingDirectory = workDir,
        extraKeys = raw(TermuxPropertyKeys.EXTRA_KEYS)?.takeIf { it.isNotEmpty() } ?: DEFAULT_EXTRA_KEYS,
        extraKeysStyle = raw(TermuxPropertyKeys.EXTRA_KEYS_STYLE)?.takeIf { it.isNotEmpty() } ?: "default",
        nightMode = nightMode,
        softKeyboardToggleBehaviour = named(
            TermuxPropertyKeys.SOFT_KEYBOARD_TOGGLE_BEHAVIOUR, TermuxSoftKeyboardToggle.entries, { it.value },
            TermuxSoftKeyboardToggle.ShowHide,
        ),
        volumeKeys = named(TermuxPropertyKeys.VOLUME_KEYS, TermuxVolumeKeys.entries, { it.value }, TermuxVolumeKeys.Virtual),
        explicitKeys = explicit,
        sourcePath = sourcePath,
    )
}

private const val LEGACY_BLACK_UI = "use-black-ui"

/**
 * The code point of an official `Ctrl+<key>` shortcut value (`getCodePointForSessionShortcuts`):
 * two parts around `+`, the first `ctrl`, the second one char or one surrogate pair.
 */
internal fun shortcutCodePoint(value: String?): Int? {
    if (value == null) return null
    val parts = value.lowercase().trim().split("+")
    if (parts.size != 2 || parts[0].trim() != "ctrl") return null
    val input = parts[1].trim()
    if (input.isEmpty() || input.length > 2) return null
    val c = input[0]
    if (!Character.isLowSurrogate(c)) return c.code
    // Mirrors the official check, which reads the pair low-surrogate first.
    if (input.length != 2 || Character.isHighSurrogate(input[1])) return null
    return Character.toCodePoint(input[1], c)
}
