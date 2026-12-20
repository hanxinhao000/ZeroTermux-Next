package dev.zerotermux.terminal.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RunCommandServiceTest {

    private val action = RunCommandIntents.ACTION

    @Test
    fun wellFormedRequestHasNoProblem() {
        assertNull(runCommandProblem(action, "/data/x/usr/bin/ls", null))
        assertNull(runCommandProblem(action, "/data/x/usr/bin/ls", "app-shell"))
        assertNull(runCommandProblem(action, "/data/x/usr/bin/ls", "terminal-session"))
    }

    @Test
    fun otherActionIsRefusedWithItsName() {
        assertEquals(
            "Invalid intent action to RunCommandService: `dev.zerotermux.OTHER`",
            runCommandProblem("dev.zerotermux.OTHER", "/x", null),
        )
        assertEquals("Invalid intent action to RunCommandService: `null`", runCommandProblem(null, "/x", null))
    }

    @Test
    fun unknownRunnerIsRefusedWithItsName() {
        assertEquals(
            "Invalid execution command runner to RunCommandService: `bogus`",
            runCommandProblem(action, "/x", "bogus"),
        )
    }

    @Test
    fun missingOrEmptyPathIsMandatory() {
        val message = "Mandatory extra missing to RunCommandService: \"dev.zerotermux.RUN_COMMAND_PATH\""
        assertEquals(message, runCommandProblem(action, null, null))
        assertEquals(message, runCommandProblem(action, "", null))
    }

    @Test
    fun actionIsCheckedBeforeTheRunnerAndThePath() {
        assertEquals(
            "Invalid intent action to RunCommandService: `x`",
            runCommandProblem("x", null, "bogus"),
        )
    }
}
