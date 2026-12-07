package io.zerotermux.next.terminal.data

import io.zerotermux.next.terminal.ScriptedTransport
import io.zerotermux.next.terminal.TerminalAi
import io.zerotermux.next.terminal.TerminalDirectory
import io.zerotermux.next.terminal.TerminalMuted
import io.zerotermux.next.terminal.TerminalPrompt
import io.zerotermux.next.terminal.TerminalTransport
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
 * session's sample transcript on start, the way the old fake transcript did.
 *
 * The AI drives it through [ScriptedTransport]: its commands get the ✦ mark and each step's
 * canned output appears a line at a time, exactly where real program output would land.
 */
internal class MockShellTransport(
    private val user: String,
    private val host: String,
    private val directory: String,
    lastCommand: String? = null,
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

    init {
        replay(lastCommand)
        emit(promptText())
    }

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

    /** The mock has no size of its own; the terminal wraps what it draws. */
    override fun resize(columns: Int, rows: Int) = Unit

    override fun close() {
        channel.close()
    }

    override fun markAiInput() {
        aiMark = true
        emit(ansi(TerminalAi) + "✦ " + ansiReset)
    }

    override fun programOutput(text: String) {
        emit("$text\r\n")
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
        val command = line.toString()
        emit("\r\n")
        recallPos = -1
        line.clear()
        cursor = 0
        aiMark = false
        if (command.trim() == "clear") {
            emit("\u001b[H\u001b[2J\u001b[3J")
        }
        if (command.isNotBlank()) history += command
        emit(promptText())
    }

    private fun interrupt() {
        // ^C shows itself, cancels the line and starts a new prompt, like readline.
        aiMark = false
        emit("^C\r\n" + promptText())
        line.clear()
        cursor = 0
        recallPos = -1
        draft = ""
    }

    private fun redrawAll() {
        emit("\u001b[H\u001b[2J\u001b[3J" + promptText() + line)
        cursorToEditPoint()
    }

    private fun backspace() {
        if (cursor == 0) return
        cursor = previousCodePoint(cursor)
        line.delete(cursor, cursor + Character.charCount(line.codePointAt(cursor)))
        redrawLine()
    }

    private fun deleteChar() {
        if (cursor >= line.length) return
        line.delete(cursor, cursor + Character.charCount(line.codePointAt(cursor)))
        redrawLine()
    }

    private fun clearLine() {
        line.clear()
        cursor = 0
        redrawLine()
    }

    private fun killToEnd() {
        if (cursor < line.length) {
            line.delete(cursor, line.length)
            redrawLine()
        }
    }

    private fun deleteWordBack() {
        val end = cursor
        var start = end
        while (start > 0 && line[start - 1] == ' ') start--
        while (start > 0 && line[start - 1] != ' ') start--
        if (start < end) {
            line.delete(start, end)
            cursor = start
            redrawLine()
        }
    }

    private fun insertText(text: String) {
        if (text.isEmpty()) return
        line.insert(cursor, text)
        cursor += text.length
        recallPos = -1
        redrawLine()
    }

    private fun redrawLine() {
        // Rewriting the whole line keeps the echo honest no matter where the cursor sits.
        emit("\r\u001b[K" + promptText() + line)
        cursorToEditPoint()
    }

    private fun cursorToEditPoint() {
        val back = displayWidth(line.substring(cursor))
        if (back > 0) emit("\u001b[${back}D")
    }

    private fun moveCursor(position: Int) {
        cursor = position.coerceIn(0, line.length)
        recallPos = -1
        redrawLine()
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
        redrawLine()
    }

    private fun previousCodePoint(position: Int): Int {
        var index = position - 1
        if (index > 0 && Character.isLowSurrogate(line[index]) && Character.isHighSurrogate(line[index - 1])) index--
        return index
    }

    // output -----------------------------------------------------------------

    private fun replay(lastCommand: String?) {
        when (lastCommand) {
            "./gradlew assembleDebug" -> {
                replayCommand("git status --short")
                plain(" M app/src/main/java/io/zerotermux/next/EnvironmentHome.kt")
                plain("?? app/src/main/java/io/zerotermux/next/TerminalScreen.kt")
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
        channel.trySend(text.toByteArray(StandardCharsets.UTF_8))
    }

    private fun displayWidth(text: String): Int {
        var width = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            width += when (cp) {
                in 0x1100..0x115F, in 0x2E80..0xA4CF, in 0xAC00..0xD7A3, in 0xF900..0xFAFF,
                in 0xFE30..0xFE6F, in 0xFF00..0xFF60, in 0xFFE0..0xFFE6, in 0x1F300..0x1FAFF,
                in 0x20000..0x3FFFD -> 2
                else -> 1
            }
            i += Character.charCount(cp)
        }
        return width
    }

    private companion object {
        const val ansiReset = "\u001b[39m"
    }
}
