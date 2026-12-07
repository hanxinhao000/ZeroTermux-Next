package io.zerotermux.next.terminal.data

import io.zerotermux.next.terminal.ScriptedTransport
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertTrue
import org.junit.Test

class MockShellTransportTest {

    /**
     * Runs [block] against a fresh shell and returns everything it emitted, ANSI codes
     * included. The shell stays silent until the first [MockShellTransport.resize], so the
     * helper reports a size before running the block.
     */
    private fun session(
        lastCommand: String? = null,
        columns: Int = 80,
        block: suspend (MockShellTransport) -> Unit,
    ): String = runBlocking {
        val transport = MockShellTransport("dev", "host", "/home/dev", lastCommand)
        val out = StringBuilder()
        val job = launch { transport.output.collect { out.append(String(it, StandardCharsets.UTF_8)) } }
        try {
            transport.resize(columns, 24)
            block(transport)
            // The collector shares this dispatcher; a few yields drain everything emitted so far.
            repeat(5) { yield() }
        } finally {
            job.cancel()
            transport.close()
        }
        out.toString()
    }

    private suspend fun type(transport: MockShellTransport, text: String) {
        transport.write(text.toByteArray(StandardCharsets.UTF_8))
    }

    @Test
    fun showsPromptWithUserHostAndDirectory() {
        val out = session { }
        assertTrue(out.contains("dev@host"))
        assertTrue(out.contains("/home/dev"))
        assertTrue(out.endsWith("$ "))
    }

    @Test
    fun waitsForFirstResizeBeforeEmitting() = runBlocking {
        val transport = MockShellTransport("dev", "host", "/home/dev", "htop")
        val out = StringBuilder()
        val job = launch { transport.output.collect { out.append(String(it, StandardCharsets.UTF_8)) } }
        try {
            type(transport, "ls")
            repeat(5) { yield() }
            // Typed input and the sample transcript both wait for the real size.
            assertTrue(out.isEmpty())
            transport.resize(54, 24)
            repeat(5) { yield() }
            assertTrue(out.contains("htop"))
            assertTrue(out.contains("dev@host"))
            assertTrue(out.endsWith("$ "))
        } finally {
            job.cancel()
            transport.close()
        }
    }

    @Test
    fun echoesTypedCharacters() {
        val out = session { type(it, "ls") }
        assertTrue(out.endsWith("$ ls"))
    }

    @Test
    fun echoesLongLinesOncePerKeystroke() {
        // At 20 columns the 20-cell prompt fills the first row and typed text wraps; each
        // keystroke echoes only its own character instead of redrawing prompt and line.
        val out = session(columns = 20) {
            type(it, "abcdefghijklmnopqrst")
        }
        assertTrue(out.split("dev@host").size == 2)
        assertTrue(out.endsWith("abcdefghijklmnopqrst"))
    }

    @Test
    fun backspaceEditsTheLine() {
        val out = session {
            type(it, "lss")
            type(it, "\u007f")
            type(it, "x")
        }
        // "lss" echoes per keystroke, the backspace erases in place, then "x" prints.
        assertTrue(out.contains("lss\b \bx"))
    }

    @Test
    fun backspaceAtRowBoundaryUsesComputedEscape() {
        // 20 columns: the prompt fills row 0 and 20 characters fill row 1, leaving the cursor
        // in the phantom column. Backspace must leave it with an explicit move and erase.
        val out = session(columns = 20) {
            type(it, "x".repeat(20))
            type(it, "\u007f")
        }
        assertTrue(out.contains("\u001b[20G"))
        assertTrue(out.contains("\u001b[1X"))
    }

    @Test
    fun midLineInsertShiftsTheTail() {
        val out = session {
            type(it, "abc")
            type(it, "\u001b[D\u001b[D")
            type(it, "X")
        }
        // Only the tail from the edit point is reprinted; the prompt is not redrawn.
        assertTrue(out.split("dev@host").size == 2)
        assertTrue(out.contains("Xbc"))
    }

    @Test
    fun columnChangeRedrawsTheInputLine() {
        val out = session {
            type(it, "ls")
            it.resize(40, 24)
            type(it, "x")
        }
        // The SIGWINCH-style redraw reprints prompt and line once at the new width.
        assertTrue(out.split("dev@host").size == 3)
        assertTrue(out.contains("ls\u001b[J"))
        assertTrue(out.endsWith("x"))
    }

    @Test
    fun enterLeavesCommandOnScreenWithoutExecuting() {
        val out = session {
            type(it, "echo hello")
            type(it, "\r")
        }
        // The echoed command stays on its line and the next prompt follows at once: nothing ran.
        assertTrue(out.contains("echo hello\r\n"))
        assertTrue(out.contains("echo hello\r\n\u001b[38;2;"))
        assertTrue(out.endsWith("$ "))
    }

    @Test
    fun clearWipesTheDisplay() {
        val out = session {
            type(it, "clear\r")
        }
        assertTrue(out.contains("[2J"))
        assertTrue(out.contains("[3J"))
        assertTrue(out.endsWith("$ "))
    }

    @Test
    fun replaysTheSessionsLastCommand() {
        val out = session("htop") { }
        assertTrue(out.contains("htop"))
        assertTrue(out.contains("CPU["))
    }

    @Test
    fun aiInputIsMarkedAndOutputPrinted() {
        val out = session {
            val scripted = it as ScriptedTransport
            scripted.markAiInput()
            type(it, "df -h")
            type(it, "\r")
            scripted.programOutput("Filesystem  Size  Used Avail")
        }
        assertTrue(out.contains("✦"))
        assertTrue(out.contains("df -h"))
        assertTrue(out.contains("Filesystem  Size  Used Avail"))
    }
}
