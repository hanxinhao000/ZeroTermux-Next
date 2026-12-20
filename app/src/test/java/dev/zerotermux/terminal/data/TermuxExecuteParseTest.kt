package dev.zerotermux.terminal.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TermuxExecuteParseTest {

    private fun accepted(parsed: TermuxExecuteParse): TermuxExecuteRequest {
        assertTrue("expected a request, got $parsed", parsed is TermuxExecuteParse.Accepted)
        return (parsed as TermuxExecuteParse.Accepted).request
    }

    private fun refused(parsed: TermuxExecuteParse): String {
        assertTrue("expected a refusal, got $parsed", parsed is TermuxExecuteParse.Refused)
        return (parsed as TermuxExecuteParse.Refused).reason
    }

    @Test
    fun foregroundRequestOpensATerminalSessionByDefault() {
        val request = accepted(
            parseTermuxExecute("/data/x/usr/bin/tool", null, null, background = false, runnerName = null),
        )
        assertEquals("/data/x/usr/bin/tool", request.executable)
        assertEquals(emptyList<String>(), request.arguments)
        assertEquals(null, request.workingDirectory)
        assertEquals(TermuxRunner.TERMINAL_SESSION, request.runner)
    }

    @Test
    fun backgroundRequestWithoutRunnerRunsAsAppShell() {
        val request = accepted(
            parseTermuxExecute("/data/x/usr/bin/tool", listOf("-n", "3"), "/home", background = true, runnerName = null),
        )
        assertEquals(TermuxRunner.APP_SHELL, request.runner)
        assertEquals(listOf("-n", "3"), request.arguments)
        assertEquals("/home", request.workingDirectory)
    }

    @Test
    fun explicitRunnerWinsOverBackgroundFlag() {
        val session = accepted(
            parseTermuxExecute("/a", null, null, background = true, runnerName = "terminal-session"),
        )
        assertEquals(TermuxRunner.TERMINAL_SESSION, session.runner)
        val shell = accepted(
            parseTermuxExecute("/a", null, null, background = false, runnerName = "app-shell"),
        )
        assertEquals(TermuxRunner.APP_SHELL, shell.runner)
    }

    @Test
    fun missingOrBlankExecutableIsRefused() {
        assertEquals("no executable was given", refused(parseTermuxExecute(null, null, null, false, null)))
        assertEquals("no executable was given", refused(parseTermuxExecute("  ", null, null, false, null)))
    }

    @Test
    fun relativeExecutableIsRefused() {
        assertEquals(
            "the executable path is not absolute",
            refused(parseTermuxExecute("usr/bin/tool", null, null, false, null)),
        )
    }

    @Test
    fun relativeWorkingDirectoryIsRefused() {
        assertEquals(
            "the working directory is not absolute",
            refused(parseTermuxExecute("/a", null, "home", false, null)),
        )
    }

    @Test
    fun unknownRunnerIsRefusedBeforeAnyProcessStarts() {
        assertEquals(
            "the runner is not one the service knows",
            refused(parseTermuxExecute("/a", null, null, false, "APP-SHELL")),
        )
    }
}
