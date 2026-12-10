package dev.zerotermux.ai

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The three approval modes, and the commands that ask whatever the mode. */
class AiApprovalTest {

    @Test
    fun runEverythingStillAsksForSensitiveAndInvisibleCommands() {
        val asks = listOf(
            "cat .env",
            "cat id_rsa",
            "cat .ssh/config",
            "cat /proc/self/environ",
            "printenv",
            "env",
            "history",
            "ls\r",           // CR submits the line early and is invisible in the command line
            "cat a\nb",       // unreachable through the parser, which rejects LF first
            "ls -la\u200B",   // zero-width space hides inside a word and shows nothing in the bar
            "echo done\u202E", // the bidi override shows a command other than the one typed
        )
        asks.forEach { assertTrue("$it should ask first", AiApproval.None.needsConfirmation(it)) }
    }

    @Test
    fun runEverythingRunsOrdinaryCommands() {
        val runs = listOf("ls -la", "rm -rf build", "git status", "sudo reboot", "echo hello", "echo 你好", "echo \uD83D\uDE04")
        runs.forEach { assertFalse("$it should run unasked", AiApproval.None.needsConfirmation(it)) }
    }

    @Test
    fun theOtherModesGateAsBefore() {
        assertFalse(AiApproval.ReadOnly.needsConfirmation("ls"))
        assertTrue(AiApproval.ReadOnly.needsConfirmation("rm -rf build"))
        assertTrue(AiApproval.Every.needsConfirmation("ls"))
    }
}
