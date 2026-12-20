package dev.zerotermux.terminal.data

/**
 * The messages of the session access service (doc/runtime.md, "Session access for plugins").
 * The plugin side repeats these numbers in its own source (upstream/patches/termux-float), so a
 * change here is a change of the contract: add a message, never renumber one.
 */
internal object SessionAccessProtocol {
    /** The signature permission a plugin must hold to bind the service. */
    const val PERMISSION = "dev.zerotermux.permission.PLUGIN_SESSIONS"

    /** Plugin to service: open a session in the default Termux environment; `replyTo` is the plugin's messenger. */
    const val MSG_OPEN = 1

    /** Plugin to service: the view settled on a new size. */
    const val MSG_RESIZE = 2

    /** Plugin to service: end the session and forget the plugin. */
    const val MSG_CLOSE = 3

    /** Service to plugin: the session runs; the data carries the byte stream under [KEY_STREAM]. */
    const val MSG_OPENED = 101

    /** Service to plugin: the session could not be opened; `arg1` is a `FAILED_*` reason. */
    const val MSG_FAILED = 102

    /** Service to plugin: the session ended and its last output was written; `arg1` is the exit status. */
    const val MSG_EXITED = 103

    const val FAILED_NO_ENVIRONMENT = 1
    const val FAILED_CANNOT_START = 2

    const val KEY_STREAM = "stream"
    const val KEY_CELL_WIDTH = "cell_width"
    const val KEY_CELL_HEIGHT = "cell_height"

    /** The exit status reported when the plugin fell behind and the session's output was cut off. */
    const val STATUS_OUTPUT_LOST = 1

    /** A size from a plugin is clamped here: a pty takes unsigned shorts and a zero size breaks emulators. */
    fun clampSize(columns: Int, rows: Int): Pair<Int, Int> =
        columns.coerceIn(MIN_COLUMNS, MAX_DIMENSION) to rows.coerceIn(MIN_ROWS, MAX_DIMENSION)

    private const val MIN_COLUMNS = 4
    private const val MIN_ROWS = 2
    private const val MAX_DIMENSION = 1000
}
