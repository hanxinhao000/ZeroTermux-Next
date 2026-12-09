package dev.zerotermux.terminal.data

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.terminal.ScriptedTransport
import dev.zerotermux.terminal.TerminalAi
import dev.zerotermux.terminal.TerminalDirectory
import dev.zerotermux.terminal.TerminalMuted
import dev.zerotermux.terminal.TerminalPrompt
import dev.zerotermux.terminal.TerminalTransport
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow

/**
 * The prototype's shell: a [TerminalTransport] that behaves like a line editor on a pty. It
 * echoes what is typed with the session's prompt, edits the line (backspace, arrows, history),
 * answers Enter with a fresh prompt — commands are recorded, never executed — and replays the
 * session's sample transcript once the terminal reports its real size.
 *
 * The AI drives it through [ScriptedTransport]: its commands get the ✦ mark and each step's
 * canned output appears a line at a time, exactly where real program output would land.
 *
 * Echoes are computed against [columns], the width the terminal last reported: printable input
 * goes out as typed and wraps on its own, backspace retreats with `\b \b` (a computed escape
 * when the character sits at a row's end), and only edits inside the line reprint the tail.
 * A column change redraws just the input line, like a shell handling SIGWINCH.
 */
internal class MockShellTransport(
    private val user: String,
    private val host: String,
    private val directory: String,
    private val lastCommand: String? = null,
) : TerminalTransport, ScriptedTransport {

    private val channel = Channel<ByteArray>(Channel.UNLIMITED)
    override val output: Flow<ByteArray> = channel.receiveAsFlow()
    private val status = MutableStateFlow<Int?>(null)
    override val exitStatus: StateFlow<Int?> = status

    // The line being edited, as a shell's readline would hold it.
    private val line = StringBuilder()
    private var cursor = 0
    private val history = mutableListOf<String>()
    private var recallPos = -1
    private var draft = ""
    // Set while the AI types on the line; the prompt keeps the ✦ mark through every redraw.
    private var aiMark = false

    // Input parsing state: bytes may split UTF-8 sequences and escape sequences across writes.
    private var utf8Tail = ByteArray(0)
    private var pendingEsc = false
    private var csi: StringBuilder? = null
    private var ss3 = false
    private var skipString = false
    private var skipStringEsc = false
    private var skipNextLf = false

    // Geometry: nothing is emitted before the first resize reports the real column count —
    // sample lines written at the emulator's default 80 columns lose their wrapped halves when
    // the surface shrinks them. [columns] then drives every wrap calculation below.
    private var sized = false
    private var columns = 80

    // Where the hardware cursor sits relative to the input area's first cell (the prompt's),
    // in libvterm terms: [areaRow]/[areaCol] plus [areaPhantom] for the deferred wrap past the
    // last column. Only meaningful while [inputActive].
    private var areaRow = 0
    private var areaCol = 0
    private var areaPhantom = false
    // False after program output: the cursor sits on a bare row with no prompt until the next
    // input or markAiInput prints one.
    private var inputActive = false

    override suspend fun write(bytes: ByteArray) {
        val data = if (utf8Tail.isEmpty()) bytes else utf8Tail + bytes
        utf8Tail = ByteArray(0)
        var i = 0
        while (i < data.size) {
            val b = data[i].toInt() and 0xFF
            if (b < 0x80) {
                accept(b)
                i++
                continue
            }
            val need = when {
                b and 0xE0 == 0xC0 -> 2
                b and 0xF0 == 0xE0 -> 3
                b and 0xF8 == 0xF0 -> 4
                else -> {
                    insertText("�")
                    i++
                    continue
                }
            }
            if (i + need > data.size) {
                utf8Tail = data.copyOfRange(i, data.size)
                break
            }
            var cp = b and (0xFF shr (need + 1))
            var valid = true
            for (k in 1 until need) {
                val bb = data[i + k].toInt() and 0xFF
                if (bb and 0xC0 != 0x80) {
                    valid = false
                    break
                }
                cp = (cp shl 6) or (bb and 0x3F)
            }
            if (valid) accept(cp) else insertText("�")
            i += if (valid) need else 1
        }
    }

    /**
     * The first resize carries the real size and unlocks all output; a later column change
     * redraws the input line the way a shell handles SIGWINCH. Row changes alone move no cell
     * of the input area, so they need no redraw.
     */
    override fun resize(columns: Int, rows: Int) {
        if (columns <= 0 || rows <= 0) return
        if (!sized) {
            sized = true
            this.columns = columns
            beginSession()
            return
        }
        if (columns == this.columns) return
        this.columns = columns
        if (inputActive) redrawInputArea()
    }

    override fun close() {
        channel.close()
    }

    override fun markAiInput() {
        aiMark = true
        if (inputActive) {
            // A prompt is already on screen; the mark is emitted at the cursor and counted as
            // part of the prompt, exactly where promptText() would draw it.
            emit(ansi(TerminalAi) + "✦ " + ansiReset)
            advanceCells(2)
        } else {
            ensureInputArea()
        }
    }

    override fun programOutput(text: String) {
        emit("$text\r\n")
        inputActive = false
    }

    // input handling ---------------------------------------------------------

    private fun accept(cp: Int) {
        // A pasted "\r\n" is one Enter, not two: the LF right after a CR is swallowed.
        if (cp != 0x0A) skipNextLf = false
        when {
            skipString -> {
                // Inside an OSC/DCS string only the string terminator matters.
                when {
                    skipStringEsc && cp == '\\'.code -> {
                        skipString = false
                        skipStringEsc = false
                    }
                    cp == 0x9C -> skipString = false
                    cp == 0x1B -> skipStringEsc = true
                    else -> skipStringEsc = false
                }
            }
            csi != null -> csiByte(cp)
            ss3 -> {
                ss3 = false
                csiFinal(cp.toChar(), "")
            }
            pendingEsc -> {
                pendingEsc = false
                when (cp) {
                    '['.code -> csi = StringBuilder()
                    'O'.code -> ss3 = true
                    ']'.code, 'P'.code, 'X'.code, '^'.code, '_'.code -> skipString = true
                    else -> accept(cp) // ESC + key is a meta prefix the mock does not model; the key still lands.
                }
            }
            cp == 0x1B -> pendingEsc = true
            cp == 0x7F || cp == 0x08 -> backspace()
            cp == 0x0D -> {
                skipNextLf = true
                enter()
            }
            cp == 0x0A -> {
                if (skipNextLf) skipNextLf = false else enter()
            }
            cp == 0x03 -> interrupt()
            cp == 0x0C -> redrawAll()
            cp == 0x09 -> Unit // no completion in the mock
            cp == 0x01 -> moveCursor(0) // ^A
            cp == 0x05 -> moveCursor(line.length) // ^E
            cp == 0x0B -> killToEnd() // ^K
            cp == 0x15 -> clearLine() // ^U
            cp == 0x17 -> deleteWordBack() // ^W
            cp < 0x20 -> Unit
            else -> insertText(String(Character.toChars(cp)))
        }
    }

    private fun csiByte(cp: Int) {
        val buf = csi ?: return
        when {
            cp in 0x40..0x7E -> {
                csi = null
                csiFinal(cp.toChar(), buf.toString())
            }
            cp == 0x1B -> {
                csi = null
                pendingEsc = true
            }
            else -> buf.append(cp.toChar())
        }
    }

    private fun csiFinal(final: Char, params: String) {
        val args = params.split(';').map { it.toIntOrNull() ?: 0 }
        val p1 = args.getOrElse(0) { 0 }
        when {
            final == '~' && p1 == 3 -> deleteChar()
            final == '~' && (p1 == 1 || p1 == 7) -> moveCursor(0)
            final == '~' && (p1 == 4 || p1 == 8) -> moveCursor(line.length)
            final == 'A' -> recall(-1)
            final == 'B' -> recall(1)
            final == 'C' -> moveCursorCodePoints(cursorCodePoints() + 1)
            final == 'D' -> moveCursorCodePoints(cursorCodePoints() - 1)
            final == 'H' -> moveCursor(0)
            final == 'F' -> moveCursor(line.length)
            // '~' with 5/6 (page keys) and everything else: the mock has no scrollback or programs.
        }
    }

    private fun enter() {
        ensureInputArea()
        val command = line.toString()
        // Finish the line where it ends, so the next prompt always lands on a fresh row even
        // when the cursor sat in the middle of a wrapped line. An end exactly on a row
        // boundary already sits at the fresh row's column 0 and needs no newline.
        val endPos = endCells()
        moveCursorToCell(endPos)
        if (endPos % columns != 0) emit("\r\n")
        recallPos = -1
        line.clear()
        cursor = 0
        aiMark = false
        if (command.trim() == "clear") {
            emit("\u001b[H\u001b[2J\u001b[3J")
        }
        if (command.isNotBlank()) history += command
        startInputArea()
    }

    private fun interrupt() {
        // ^C shows itself, cancels the line and starts a new prompt, like readline.
        ensureInputArea()
        aiMark = false
        moveCursorToCell(endCells())
        emit("^C\r\n")
        line.clear()
        cursor = 0
        recallPos = -1
        draft = ""
        startInputArea()
    }

    private fun redrawAll() {
        ensureInputArea()
        emit("\u001b[H\u001b[2J\u001b[3J")
        resetAreaTracking()
        redrawInputArea()
    }

    private fun backspace() {
        ensureInputArea()
        if (cursor == 0) return
        val atEnd = cursor == line.length
        val pos = posCells()
        val prev = previousCodePoint(cursor)
        val cp = line.codePointAt(prev)
        val width = charWidth(cp)
        val charStart = pos - width
        // `\b \b` only reaches the character when it is the last one and sits on the cursor's
        // own row; a tail or a row boundary takes the reprint/explicit-erase paths instead.
        val simple = atEnd && !areaPhantom && pos % columns != 0
        cursor = prev
        line.delete(prev, prev + Character.charCount(cp))
        when {
            !atEnd -> repaintFrom(cursor)
            simple -> {
                emit("\b".repeat(width) + " \b")
                repeat(width) { retreatCell() }
                advanceCellWidth(1)
                retreatCell()
            }
            else -> {
                moveCursorToCell(charStart)
                emit("\u001b[${width}X")
            }
        }
    }

    private fun deleteChar() {
        ensureInputArea()
        if (cursor >= line.length) return
        line.delete(cursor, cursor + Character.charCount(line.codePointAt(cursor)))
        repaintFrom(cursor)
    }

    private fun clearLine() {
        ensureInputArea()
        line.clear()
        cursor = 0
        // The edit point sits right after the prompt; everything below it is stale.
        moveCursorToCell(posCells())
        emit("\u001b[J")
    }

    private fun killToEnd() {
        ensureInputArea()
        if (cursor < line.length) {
            line.delete(cursor, line.length)
            repaintFrom(cursor)
        }
    }

    private fun deleteWordBack() {
        ensureInputArea()
        val end = cursor
        var start = end
        while (start > 0 && line[start - 1] == ' ') start--
        while (start > 0 && line[start - 1] != ' ') start--
        if (start < end) {
            line.delete(start, end)
            cursor = start
            repaintFrom(cursor)
        }
    }

    private fun insertText(text: String) {
        if (text.isEmpty()) return
        ensureInputArea()
        val atEnd = cursor == line.length
        val editStart = cursor
        line.insert(cursor, text)
        cursor += text.length
        recallPos = -1
        if (atEnd) emitText(text) else repaintFrom(editStart)
    }

    private fun moveCursor(position: Int) {
        ensureInputArea()
        cursor = position.coerceIn(0, line.length)
        recallPos = -1
        moveCursorToCell(posCells())
    }

    private fun moveCursorCodePoints(target: Int) {
        val total = line.codePointCount(0, line.length)
        val clamped = target.coerceIn(0, total)
        var index = 0
        var count = 0
        while (count < clamped) {
            index += Character.charCount(line.codePointAt(index))
            count++
        }
        moveCursor(index)
    }

    private fun cursorCodePoints(): Int = line.codePointCount(0, cursor)

    private fun recall(step: Int) {
        ensureInputArea()
        if (history.isEmpty()) return
        if (recallPos == -1) {
            draft = line.toString()
            recallPos = history.size
        }
        val next = (recallPos + step).coerceIn(0, history.size)
        recallPos = next
        val text = if (next == history.size) draft else history[next]
        line.clear()
        line.append(text)
        cursor = line.length
        redrawInputArea()
    }

    private fun previousCodePoint(position: Int): Int {
        var index = position - 1
        if (index > 0 && Character.isLowSurrogate(line[index]) && Character.isHighSurrogate(line[index - 1])) index--
        return index
    }

    // session start ----------------------------------------------------------

    /** Replays the sample transcript, then opens the live prompt once the real size is known. */
    private fun beginSession() {
        replay(lastCommand)
        startInputArea()
    }

    /** Prints the prompt at the cursor and starts tracking the input area there. */
    private fun startInputArea() {
        inputActive = true
        resetAreaTracking()
        emit(promptText())
        advanceCells(promptCells())
    }

    /** Prints a prompt when program output left the cursor on a bare row. */
    private fun ensureInputArea() {
        if (!sized || inputActive) return
        startInputArea()
    }

    // geometry ----------------------------------------------------------------

    /** Reprints the whole input area at the current column count and erases stale cells below. */
    private fun redrawInputArea() {
        moveCursorToCell(0)
        emit(promptText())
        advanceCells(promptCells())
        emitText(line.toString())
        emit("\u001b[J")
        moveCursorToCell(posCells())
    }

    /**
     * Reprints the line from string index [from] to its end, erases the stale tail and
     * returns the cursor to the edit point. The hardware cursor is first moved onto the
     * cell where [from] begins, so mid-line edits shift the tail left like a real editor.
     */
    private fun repaintFrom(from: Int) {
        moveCursorToCell(posCellsFor(from))
        emitText(line.substring(from))
        emit("\u001b[J")
        moveCursorToCell(posCells())
    }

    /** Cell offset of the edit point within the input area. */
    private fun posCells(): Int = posCellsFor(cursor)

    /** Cell offset of the cell where string index [index] begins. */
    private fun posCellsFor(index: Int): Int =
        promptCells() + displayWidth(line.substring(0, index))

    /** Cell offset just past the last line character. */
    private fun endCells(): Int = promptCells() + displayWidth(line.toString())

    /** Visible width of the prompt as printed by [promptText]. */
    private fun promptCells(): Int =
        displayWidth("$user@$host") + 1 + displayWidth(directory) + 2 + if (aiMark) 2 else 0

    /**
     * Moves the hardware cursor to the cell at offset [pos] within the input area. Column
     * positions always land non-phantom: a boundary offset reads as the next row's column 0,
     * which prints and erases identically.
     */
    private fun moveCursorToCell(pos: Int) {
        val targetRow = pos / columns
        val targetCol = pos % columns
        val dRow = targetRow - areaRow
        if (dRow == 0 && targetCol == areaCol && !areaPhantom) return
        if (dRow > 0) emit("\u001b[${dRow}B") else if (dRow < 0) emit("\u001b[${-dRow}A")
        if (targetCol != areaCol || areaPhantom) emit("\u001b[${targetCol + 1}G")
        areaRow = targetRow
        areaCol = targetCol
        areaPhantom = false
    }

    private fun resetAreaTracking() {
        areaRow = 0
        areaCol = 0
        areaPhantom = false
    }

    /** libvterm's BS: step left one cell; at column 0 nothing moves and the phantom survives. */
    private fun retreatCell() {
        if (areaCol > 0) {
            areaCol--
            areaPhantom = false
        }
    }

    /** Advances the tracked cursor as libvterm would after printing a glyph [width] cells wide. */
    private fun advanceCellWidth(width: Int) {
        var w = width
        if (areaPhantom || areaCol + w > columns) {
            areaRow++
            areaCol = 0
            areaPhantom = false
            w = minOf(w, columns)
        }
        if (areaCol + w >= columns) areaPhantom = true else areaCol += w
    }

    private fun advanceCells(cells: Int) {
        repeat(cells) { advanceCellWidth(1) }
    }

    /** Emits [text] and advances the tracked cursor as if it had been printed. */
    private fun emitText(text: String) {
        if (text.isEmpty()) return
        emit(text)
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            advanceCellWidth(charWidth(cp))
            i += Character.charCount(cp)
        }
    }

    // output -----------------------------------------------------------------

    private fun replay(lastCommand: String?) {
        when (lastCommand) {
            "./gradlew assembleDebug" -> {
                replayCommand("git status --short")
                plain(" M app/src/main/java/dev/zerotermux/EnvironmentHome.kt")
                plain("?? app/src/main/java/dev/zerotermux/TerminalScreen.kt")
                replayCommand("./gradlew assembleDebug")
                muted("> Task :app:compileDebugKotlin")
                muted("> Task :app:dexBuilderDebug")
                muted("> Task :app:packageDebug")
                plain("")
                plain("BUILD SUCCESSFUL in 41s")
                plain("34 actionable tasks: 9 executed, 25 up-to-date")
            }
            "htop" -> {
                replayCommand("htop")
                muted("  CPU[||||        12.4%]   Tasks: 38, 61 thr; 1 running")
                muted("  Mem[|||||   1.21G/3.80G]   Load average: 0.31 0.22 0.18")
                muted("  Swp[          0K/1.00G]   Uptime: 00:42:07")
                plain("")
                muted("    PID USER      CPU% MEM%  Command")
                plain("   1342 dev        8.1  6.3  java -Xmx2g org.gradle.launcher.daemon")
                plain("    912 dev        1.2  0.4  htop")
            }
            null -> Unit
            else -> replayCommand(lastCommand)
        }
    }

    private fun replayCommand(command: String) {
        history += command
        emit(promptText() + command + "\r\n")
    }

    private fun plain(text: String) = emit("$text\r\n")

    private fun muted(text: String) = emit(ansi(TerminalMuted) + text + ansiReset + "\r\n")

    private fun promptText() = buildString {
        append(ansi(TerminalPrompt)).append("$user@$host").append(ansiReset)
        append(':')
        append(ansi(TerminalDirectory)).append(directory).append(ansiReset)
        append("$ ")
        if (aiMark) append(ansi(TerminalAi)).append("✦ ").append(ansiReset)
    }

    private fun ansi(color: androidx.compose.ui.graphics.Color): String {
        fun channel(value: Float) = (value * 255f).toInt().coerceIn(0, 255)
        return "\u001b[38;2;${channel(color.red)};${channel(color.green)};${channel(color.blue)}m"
    }

    private fun emit(text: String) {
        if (!sized) return
        channel.trySend(text.toByteArray(StandardCharsets.UTF_8))
    }

    private fun displayWidth(text: String): Int {
        var width = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            width += charWidth(cp)
            i += Character.charCount(cp)
        }
        return width
    }

    private fun charWidth(cp: Int): Int = when (cp) {
        in 0x1100..0x115F, in 0x2E80..0xA4CF, in 0xAC00..0xD7A3, in 0xF900..0xFAFF,
        in 0xFE30..0xFE6F, in 0xFF00..0xFF60, in 0xFFE0..0xFFE6, in 0x1F300..0x1FAFF,
        in 0x20000..0x3FFFD -> 2
        else -> 1
    }

    private companion object {
        const val ansiReset = "\u001b[39m"
    }
}

/**
 * The `user@host` the mock shell's prompt shows for [environment]: Termux's fixed app uid on
 * localhost, the image's own short name on the named distributions, and the rootfs catalog
 * entry's distribution id for "other" images — "linux" when the environment never came from
 * the catalog.
 */
internal fun mockShellIdentity(environment: LinuxEnvironment): Pair<String, String> =
    when (environment.distribution) {
        Distribution.Termux -> "u0_a312" to "localhost"
        Distribution.Debian -> "dev" to "debian"
        Distribution.Ubuntu -> "dev" to "ubuntu"
        Distribution.Alpine -> "root" to "alpine"
        Distribution.Other, Distribution.Kali, Distribution.Arch, Distribution.Fedora, Distribution.Rocky, Distribution.OpenSuse, Distribution.OpenEuler, Distribution.Void -> "dev" to (environment.rootfs?.distribution ?: "linux")
    }
