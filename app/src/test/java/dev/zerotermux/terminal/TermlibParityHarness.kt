package dev.zerotermux.terminal

import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalOutput
import com.termux.terminal.TerminalSessionClient
import org.connectbot.terminal.CursorPosition
import org.connectbot.terminal.SIXEL_PRINT
import org.connectbot.terminal.SixelDecoder
import org.connectbot.terminal.SixelImage
import org.connectbot.terminal.TermRect
import org.connectbot.terminal.TerminalCallbacks
import org.connectbot.terminal.TerminalNative
import org.connectbot.terminal.TerminalProperty
import org.connectbot.terminal.TerminalTextDecoder
import java.io.ByteArrayOutputStream
import java.lang.reflect.Proxy
import java.nio.ByteBuffer

/**
 * The two terminals the parity tests drive side by side: termlib (libvterm through
 * the host build of its JNI library) and the official Termux emulator compiled from the
 * pinned termux-app source (upstream/termux-app.json). Both expose the same three
 * operations: feed bytes, read the cursor column, and collect what the terminal sends
 * back to the program.
 */
internal interface ParityTerminal : AutoCloseable {
    fun feed(bytes: ByteArray)
    fun cursorColumn(): Int
    fun cursorRow(): Int

    /** Everything the terminal has sent back to the program since the last [takeReplies]. */
    fun takeReplies(): ByteArray

    /** The window title the program set; empty before any title. */
    fun title(): String

    /** The texts the program put on the clipboard with OSC 52 since the last call. */
    fun takeClipboard(): List<String>

    /**
     * A mouse event the way the official emulator takes it: [button] 0 left, 1 middle, 2 right,
     * 32 for left button motion, [column] and [row] from 1.
     */
    fun mouse(button: Int, column: Int, row: Int, pressed: Boolean)
}

/**
 * Loads termlib's host build. prepare writes it to build/termlib-host and the Gradle test
 * task points zt.termlibHostDir at that folder; without it the native side cannot run,
 * so the tests fail with the command that produces it instead of skipping.
 */
internal object TermlibHostLibrary {
    private const val PROPERTY = "zt.termlibHostDir"

    fun ensureLoaded() {
        val dir = System.getProperty(PROPERTY)
            ?: error("$PROPERTY is not set: run python3 tools/upstream.py prepare, then run the tests through Gradle")
        val library = System.mapLibraryName("jni_cb_term")
        check(java.io.File(dir, library).isFile) {
            "$library is missing in $dir: run python3 tools/upstream.py prepare"
        }
        // The native loader resolves the library by name through java.library.path, which the
        // test task sets to the same folder.
    }
}

/**
 * termlib's libvterm, driven through the same JNI wrapper the app uses. With [termux] set it
 * is the Termux session variant, the one that has to match the official emulator; without it,
 * the distribution variant, whose own answers stay as they were. The host's colours and cell
 * size are the official emulator's defaults, so that both sides start from the same state.
 */
internal const val CELL_WIDTH = 10
internal const val CELL_HEIGHT = 20

internal class TermlibTerminal(private val columns: Int, rows: Int, termux: Boolean = false) : ParityTerminal {
    private val replies = ByteArrayOutputStream()
    private val decoder = TerminalTextDecoder()
    private var title = ""
    private val clipboard = ArrayList<String>()

    /** How many pieces of an image command (Kitty graphics or OSC 1337) reached the host. */
    var imageFragments = 0
        private set

    /** The last Sixel picture the host decoded, and the cell it began in (row and column from 0). */
    var sixel: SixelImage? = null
        private set
    var sixelCell: Pair<Int, Int>? = null
        private set
    private var sixelData = ByteArrayOutputStream()
    private var sixelStart = 0 to 0
    private var cursor = CursorPosition(0, 0)
    private val scratch = ByteBuffer.allocateDirect(64 * 1024)
    private val native: TerminalNative

    init {
        TermlibHostLibrary.ensureLoaded()
        native = TerminalNative(object : TerminalCallbacks {
            override fun cellBuffer(): ByteBuffer = scratch
            override fun damage(startRow: Int, endRow: Int, startCol: Int, endCol: Int): Int = 0
            override fun moverect(dest: TermRect, src: TermRect): Int = 0
            override fun moveCursor(pos: CursorPosition, oldPos: CursorPosition, visible: Boolean): Int {
                cursor = pos
                return 0
            }
            override fun setTermProp(prop: Int, value: TerminalProperty): Int = 0
            override fun onImageFragment(
                kitty: Boolean, data: ByteArray, initial: Boolean, final: Boolean, row: Int, col: Int,
            ): Long {
                imageFragments++
                return -1
            }
            override fun onSixelFragment(data: ByteArray, initial: Boolean, final: Boolean, row: Int, col: Int): Long {
                if (initial) {
                    sixelData = ByteArrayOutputStream()
                    sixelStart = row to col
                }
                sixelData.write(data)
                if (!final) return 0
                val decoded = SixelDecoder.decode(
                    sixelData.toByteArray(), sixelData.size(), CELL_WIDTH, CELL_HEIGHT,
                    (columns - sixelStart.second).coerceAtLeast(1), 16L * 1024 * 1024,
                )
                if (decoded.printFrom >= 0) return SIXEL_PRINT or decoded.printFrom.toLong()
                val image = decoded.image ?: return 0
                sixel = image
                sixelCell = sixelStart
                return image.movement
            }
            override fun bell(): Int = 0
            override fun pushScrollbackLine(
                cols: Int, start: Int, count: Int, wordCount: Int, cells: ByteBuffer, continuesPrevious: Boolean,
            ): Int = 0
            override fun popScrollbackLine(cols: Int, start: Int, count: Int, cells: ByteBuffer): Int = 0
            override fun clearScrollback(): Int = 0
            override fun onKeyboardInput(data: ByteArray): Int {
                replies.write(data)
                return 0
            }
            override fun onTextFragment(
                kind: Int, command: Int, data: ByteArray, initial: Boolean, final: Boolean,
                cursorRow: Int, cursorCol: Int,
            ): Int {
                val text = decoder.accept(kind, command, data, initial, final) ?: return 1
                when {
                    kind == TerminalTextDecoder.PROPERTY && command == TITLE_PROPERTY -> title = text
                    // The app ignores an empty clipboard text as well.
                    kind == TerminalTextDecoder.CLIPBOARD && text.isNotEmpty() -> clipboard += text
                }
                return 1
            }
        })
        native.resize(rows, columns)
        native.setDefaultColors(0xFFFFFFFF.toInt(), 0xFF000000.toInt())
        if (termux) {
            native.setTermux(true)
            native.setPixelMetrics(CELL_WIDTH, CELL_HEIGHT, 0, 0)
        }
    }

    override fun feed(bytes: ByteArray) {
        native.writeInput(bytes)
    }

    override fun cursorColumn(): Int = cursor.col

    override fun cursorRow(): Int = cursor.row

    override fun takeReplies(): ByteArray = replies.toByteArray().also { replies.reset() }

    override fun title(): String = title

    override fun takeClipboard(): List<String> = clipboard.toList().also { clipboard.clear() }

    override fun mouse(button: Int, column: Int, row: Int, pressed: Boolean) {
        native.dispatchMouseMove(row - 1, column - 1, 0)
        if (button != MOTION) native.dispatchMouseButton(button + 1, pressed, 0)
    }

    override fun close() = native.close()

    private companion object {
        const val TITLE_PROPERTY = 4
        const val MOTION = 32
    }
}

/** The official Termux emulator from the pinned source tree, unmodified. */
internal class OfficialTerminal(columns: Int, rows: Int) : ParityTerminal {
    private val replies = ByteArrayOutputStream()
    private var title = ""
    private val clipboard = ArrayList<String>()
    private val emulator: TerminalEmulator

    init {
        val output = object : TerminalOutput() {
            override fun write(data: ByteArray, offset: Int, count: Int) {
                replies.write(data, offset, count)
            }

            override fun titleChanged(oldTitle: String?, newTitle: String?) {
                title = newTitle.orEmpty()
            }

            override fun onCopyTextToClipboard(text: String?) {
                if (!text.isNullOrEmpty()) clipboard += text
            }
            override fun onPasteTextFromClipboard() = Unit
            override fun onBell() = Unit
            override fun onColorsChanged() = Unit
        }
        // The session client only receives notifications and logs; a dynamic proxy with
        // default answers covers the whole interface without restating it.
        val client = Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(TerminalSessionClient::class.java),
        ) { _, method, _ ->
            when (method.returnType) {
                java.lang.Boolean.TYPE -> false
                java.lang.Integer.TYPE -> 0
                else -> null
            }
        } as TerminalSessionClient
        emulator = TerminalEmulator(output, columns, rows, CELL_WIDTH, CELL_HEIGHT, 2000, client)
    }

    override fun feed(bytes: ByteArray) {
        emulator.append(bytes, bytes.size)
    }

    override fun cursorColumn(): Int = emulator.cursorCol

    override fun cursorRow(): Int = emulator.cursorRow

    override fun takeReplies(): ByteArray = replies.toByteArray().also { replies.reset() }

    override fun title(): String = title

    override fun takeClipboard(): List<String> = clipboard.toList().also { clipboard.clear() }

    override fun mouse(button: Int, column: Int, row: Int, pressed: Boolean) =
        emulator.sendMouseEvent(button, column, row, pressed)

    /**
     * The first Sixel picture anywhere on the screen or in its history: width, height and ARGB pixels.
     * A picture that made the screen scroll is no longer where it began.
     */
    fun sixelAnywhere(): Triple<Int, Int, IntArray>? {
        val screen = emulator.screen
        var bitmap: android.graphics.Bitmap? = null
        search@ for (row in -screen.activeTranscriptRows until emulator.rows) {
            for (column in 0 until emulator.columns) {
                bitmap = screen.getSixelBitmap(screen.getStyleAt(row, column))
                if (bitmap != null) break@search
            }
        }
        val found = bitmap ?: return null
        val pixels = IntArray(found.width * found.height)
        found.getPixels(pixels, 0, found.width, 0, 0, found.width, found.height)
        return Triple(found.width, found.height, pixels)
    }

    override fun close() = Unit
}
