package io.zerotermux.next.terminal.data

import io.zerotermux.next.terminal.ScriptedTransport
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertTrue
import org.junit.Test

class MockShellTransportTest {

    /** Runs [block] against a fresh shell and returns everything it emitted, ANSI codes included. */
    private fun session(lastCommand: String? = null, block: suspend (MockShellTransport) -> Unit): String = runBlocking {
        val transport = MockShellTransport("dev", "host", "/home/dev", lastCommand)
        val out = StringBuilder()
        val job = launch { transport.output.collect { out.append(String(it, StandardCharsets.UTF_8)) } }
        try {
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
    fun echoesTypedCharacters() {
        val out = session { type(it, "ls") }
        assertTrue(out.endsWith("$ ls"))
    }

    @Test
    fun backspaceEditsTheLine() {
        val out = session {
            type(it, "lss")
            type(it, "\u007f")
            type(it, "x")
        }
        assertTrue(out.endsWith("$ lsx"))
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
