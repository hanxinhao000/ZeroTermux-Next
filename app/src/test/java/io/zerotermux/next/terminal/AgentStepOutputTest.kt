package io.zerotermux.next.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentStepOutputTest {

    @Test
    fun outputIsEverythingAfterTheEchoedCommandLine() {
        val before = "old scrollback\nuser@host:~$ ls -la"
        val after = "old scrollback\nuser@host:~$ ls -la\ntotal 8\nfile1\nfile2\nuser@host:~$ "
        assertEquals(
            listOf("total 8", "file1", "file2", "user@host:~$ "),
            agentStepOutputLines(before, after, "ls -la"),
        )
    }

    @Test
    fun longCommandIsAnchoredByItsTail() {
        val command = "grep -rn tokenName src/main/java/io/zerotermux"
        val before = "user@host:~$ $command"
        val after = "user@host:~$ $command\nsrc/a.kt:12:tokenName\nsrc/b.kt:40:tokenName\nuser@host:~$ "
        assertEquals(
            listOf("src/a.kt:12:tokenName", "src/b.kt:40:tokenName", "user@host:~$ "),
            agentStepOutputLines(before, after, command),
        )
    }

    @Test
    fun missingEchoFallsBackToNewlyGainedLines() {
        // The screen was cleared (e.g. by `clear` or a fullscreen program): no echoed line exists.
        val before = "user@host:~$ clear"
        val after = "fresh screen\nline one\nline two\nuser@host:~$ "
        val output = agentStepOutputLines(before, after, "somecommandthatislong")
        assertEquals(listOf("user@host:~$ "), output.takeLast(1))
        assertTrue(output.contains("line one") && output.contains("line two"))
    }

    @Test
    fun unchangedScreenMeansNoOutput() {
        val same = "user@host:~$ ls"
        assertEquals(emptyList<String>(), agentStepOutputLines(same, same, "ls"))
    }

    @Test
    fun outputIsCappedAtTheLastLines() {
        val before = "user@host:~$ seq 1 500"
        val body = (1..500).joinToString("\n") { "out $it" }
        val after = "user@host:~$ seq 1 500\n$body\nuser@host:~$ "
        val output = agentStepOutputLines(before, after, "seq 1 500")
        assertEquals(120, output.size)
        assertEquals("out 500", output[output.size - 2])
    }

    @Test
    fun shortCommandStillFindsItsEchoedLine() {
        val before = "user@host:~$ ls"
        val after = "user@host:~$ ls\na\nb\nuser@host:~$ "
        assertEquals(
            listOf("a", "b", "user@host:~$ "),
            agentStepOutputLines(before, after, "ls"),
        )
    }
}
