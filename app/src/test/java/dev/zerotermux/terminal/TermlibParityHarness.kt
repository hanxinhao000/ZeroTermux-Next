package dev.zerotermux.terminal

import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalOutput
import com.termux.terminal.TerminalSessionClient
import org.connectbot.terminal.CursorPosition
import org.connectbot.terminal.TermRect
import org.connectbot.terminal.TerminalCallbacks
import org.connectbot.terminal.TerminalNative
import org.connectbot.terminal.TerminalProperty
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

/** termlib's libvterm, driven through the same JNI wrapper the app uses. */
internal class TermlibTerminal(columns: Int, rows: Int) : ParityTerminal {
    private val replies = ByteArrayOutputStream()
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
            ): Int = 0
        })
        native.resize(rows, columns)
    }

    override fun feed(bytes: ByteArray) {
        native.writeInput(bytes)
    }

    override fun cursorColumn(): Int = cursor.col

    override fun cursorRow(): Int = cursor.row

    override fun takeReplies(): ByteArray = replies.toByteArray().also { replies.reset() }

    override fun close() = native.close()
}

/** The official Termux emulator from the pinned source tree, unmodified. */
internal class OfficialTerminal(columns: Int, rows: Int) : ParityTerminal {
    private val replies = ByteArrayOutputStream()
    private val emulator: TerminalEmulator

    init {
        val output = object : TerminalOutput() {
            override fun write(data: ByteArray, offset: Int, count: Int) {
                replies.write(data, offset, count)
            }

            override fun titleChanged(oldTitle: String?, newTitle: String?) = Unit
            override fun onCopyTextToClipboard(text: String?) = Unit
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
        emulator = TerminalEmulator(output, columns, rows, 10, 20, 2000, client)
    }

    override fun feed(bytes: ByteArray) {
        emulator.append(bytes, bytes.size)
    }

    override fun cursorColumn(): Int = emulator.cursorCol

    override fun cursorRow(): Int = emulator.cursorRow

    override fun takeReplies(): ByteArray = replies.toByteArray().also { replies.reset() }

    override fun close() = Unit
}
