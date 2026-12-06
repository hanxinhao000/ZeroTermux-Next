package io.zerotermux.next.terminal

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.delay

/**
 * The prototype's command line for one session: what is typed, the cursor, the commands entered so
 * far and the modifier keys held from the extra keys row. Commands are recorded, not run; the real
 * terminal view replaces this when the runtime core lands.
 */
@Stable
internal class TerminalInput {
    var line by mutableStateOf(TextFieldValue(""))
        private set
    /** Commands entered in this session, oldest first. */
    val entered = mutableStateListOf<TerminalEntry>()
    /** Set by `clear`, Ctrl+L and "Reset terminal": the screen starts empty from here. */
    var cleared by mutableStateOf(false)
        private set
    var ctrl by mutableStateOf(false)
        private set
    var alt by mutableStateOf(false)
        private set
    private var recall: Int? = null

    /** From the hidden text field: typing, deleting, Enter and the IME moving the cursor. */
    fun edit(value: TextFieldValue) {
        val typed = value.text.length - line.text.length
        if (ctrl && typed == 1) {
            val char = value.text[value.selection.start - 1]
            ctrl = false
            control(char)
            return
        }
        if (alt && typed == 1) {
            val char = value.text[value.selection.start - 1]
            alt = false
            when (char) {
                'b' -> moveTo(line.text.lastIndexOf(' ', (line.selection.start - 2).coerceAtLeast(0)).let { if (it < 0) 0 else it + 1 })
                'f' -> moveTo(line.text.indexOf(' ', line.selection.start + 1).let { if (it < 0) line.text.length else it })
                else -> edit(value)
            }
            return
        }
        val newline = value.text.indexOf('\n')
        if (newline < 0) {
            line = value
        } else {
            // Pasted or typed line breaks enter each complete line, as a shell would.
            val parts = value.text.split('\n')
            parts.dropLast(1).forEach(::submit)
            line = TextFieldValue(parts.last(), TextRange(parts.last().length))
        }
    }

    /** Enter: the line is entered and a new one starts. */
    fun enter() {
        submit(line.text)
        line = TextFieldValue("")
    }

    fun paste(text: String) {
        val start = line.selection.min
        val end = line.selection.max
        val merged = line.text.substring(0, start) + text + line.text.substring(end)
        edit(TextFieldValue(merged, TextRange(start + text.length)))
    }

    fun key(label: String) {
        when (label) {
            "CTRL" -> ctrl = !ctrl
            "ALT" -> alt = !alt
            "ESC" -> alt = false
            "TAB" -> complete()
            "/", "-" -> if (ctrl) ctrl = false else insert(label)
            "←" -> moveTo(line.selection.start - 1)
            "→" -> moveTo(line.selection.start + 1)
            "HOME" -> moveTo(0)
            "END" -> moveTo(line.text.length)
            "↑" -> recall(-1)
            "↓" -> recall(1)
        }
    }

    /** The AI types a command the way a person would, so its work is visible on the line. */
    suspend fun typeForAi(command: String) {
        line = TextFieldValue("")
        command.indices.forEach { end ->
            line = TextFieldValue(command.substring(0, end + 1), TextRange(end + 1))
            delay(AI_TYPING_MS)
        }
    }

    /** The AI enters the command on the line; its output then appears a line at a time. */
    suspend fun enterForAi(command: String, output: List<String>) {
        val entry = TerminalEntry(command, byAi = true)
        entered += entry
        line = TextFieldValue("")
        output.forEach {
            delay(AI_OUTPUT_LINE_MS)
            entry.output += it
        }
    }

    /** Stopping the AI clears whatever it was typing. */
    fun clearLine() {
        line = TextFieldValue("")
    }

    fun reset() {
        entered.clear()
        cleared = true
        line = TextFieldValue("")
        ctrl = false
        alt = false
    }

    private fun control(char: Char) {
        when (char.lowercaseChar()) {
            'c' -> {
                entered += TerminalEntry(line.text, cancelled = true)
                line = TextFieldValue("")
                recall = null
            }
            'l' -> reset()
            'a' -> moveTo(0)
            'e' -> moveTo(line.text.length)
            'u' -> line = TextFieldValue(line.text.substring(line.selection.start), TextRange(0))
        }
    }

    private fun submit(command: String) {
        recall = null
        if (command.trim() == "clear") {
            reset()
            return
        }
        entered += TerminalEntry(command)
    }

    /** Completes the first word from common commands, as far as all matches agree. */
    private fun complete() {
        val beforeCursor = line.text.substring(0, line.selection.start)
        if (' ' in beforeCursor || beforeCursor.isEmpty()) return
        val matches = CommonCommands.filter { it.startsWith(beforeCursor) }
        if (matches.isEmpty()) return
        val common = matches.reduce { a, b -> a.commonPrefixWith(b) }
        insert(common.removePrefix(beforeCursor) + if (matches.size == 1) " " else "")
    }

    private fun insert(text: String) {
        if (text.isNotEmpty()) paste(text)
    }

    private fun moveTo(position: Int) {
        line = line.copy(selection = TextRange(position.coerceIn(0, line.text.length)))
    }

    private fun recall(step: Int) {
        val commands = entered.filter { !it.cancelled && it.command.isNotBlank() }.map { it.command }
        if (commands.isEmpty()) return
        val next = ((recall ?: commands.size) + step).coerceIn(0, commands.size)
        recall = next
        val text = commands.getOrNull(next).orEmpty()
        line = TextFieldValue(text, TextRange(text.length))
    }
}

private val CommonCommands = listOf(
    "apt", "cat", "cd", "clear", "cp", "curl", "echo", "exit", "git", "grep", "htop", "less", "ls", "mkdir",
    "mv", "nano", "pkg", "pwd", "python3", "rm", "ssh", "sudo", "tar", "top", "uname", "vim", "wget",
)

/** One command in the session's history, with its output and whether the AI ran it. */
@Stable
internal class TerminalEntry(val command: String, val cancelled: Boolean = false, val byAi: Boolean = false) {
    val output = mutableStateListOf<String>()
}

private const val AI_TYPING_MS = 18L
private const val AI_OUTPUT_LINE_MS = 160L
