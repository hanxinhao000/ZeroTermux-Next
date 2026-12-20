package dev.zerotermux.terminal.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TermuxExecuteParseTest {

    private fun input(
        dataPath: String? = "/data/x/usr/bin/tool",
        arguments: List<String>? = null,
        workingDirectory: String? = null,
        background: Boolean = false,
        runnerName: String? = null,
        stdin: String? = null,
        shellName: String? = null,
        shellCreateMode: String? = null,
        sessionAction: String? = null,
        logLevel: String? = null,
        resultDirectory: String? = null,
    ) = TermuxExecuteInput(
        dataPath = dataPath,
        arguments = arguments,
        workingDirectory = workingDirectory,
        background = background,
        runnerName = runnerName,
        stdin = stdin,
        shellName = shellName,
        shellCreateMode = shellCreateMode,
        sessionAction = sessionAction,
        logLevel = logLevel,
        resultDirectory = resultDirectory,
    )

    private fun accepted(parsed: TermuxExecuteParse): TermuxExecuteRequest {
        assertTrue("expected a request, got $parsed", parsed is TermuxExecuteParse.Accepted)
        return (parsed as TermuxExecuteParse.Accepted).request
    }

    private fun refused(parsed: TermuxExecuteParse): TermuxExecuteParse.Refused {
        assertTrue("expected a refusal, got $parsed", parsed is TermuxExecuteParse.Refused)
        return parsed as TermuxExecuteParse.Refused
    }

    @Test
    fun foregroundRequestOpensATerminalSessionByDefault() {
        val request = accepted(parseTermuxExecute(input()))
        assertEquals("/data/x/usr/bin/tool", request.executable)
        assertEquals(emptyList<String>(), request.arguments)
        assertNull(request.workingDirectory)
        assertEquals(TermuxRunner.TERMINAL_SESSION, request.runner)
    }

    @Test
    fun backgroundRequestWithoutRunnerRunsAsAppShell() {
        val request = accepted(
            parseTermuxExecute(input(arguments = listOf("-n", "3"), workingDirectory = "/home", background = true)),
        )
        assertEquals(TermuxRunner.APP_SHELL, request.runner)
        assertEquals(listOf("-n", "3"), request.arguments)
        assertEquals("/home", request.workingDirectory)
    }

    @Test
    fun explicitRunnerWinsOverBackgroundFlag() {
        assertEquals(
            TermuxRunner.TERMINAL_SESSION,
            accepted(parseTermuxExecute(input(background = true, runnerName = "terminal-session"))).runner,
        )
        assertEquals(
            TermuxRunner.APP_SHELL,
            accepted(parseTermuxExecute(input(background = false, runnerName = "app-shell"))).runner,
        )
    }

    @Test
    fun emptyRunnerIsTheSameAsNone() {
        assertEquals(TermuxRunner.APP_SHELL, accepted(parseTermuxExecute(input(background = true, runnerName = ""))).runner)
    }

    @Test
    fun unknownRunnerIsRefusedBeforeAnythingElseAndNothingGoesBack() {
        val refusal = refused(parseTermuxExecute(input(dataPath = "relative", runnerName = "APP-SHELL")))
        assertEquals("Invalid execution command runner to TermuxService: `APP-SHELL`", refusal.reason)
        assertFalse(refusal.reportable)
    }

    @Test
    fun relativeExecutableIsRefusedAndReported() {
        val refusal = refused(parseTermuxExecute(input(dataPath = "usr/bin/tool")))
        assertEquals("The executable path \"usr/bin/tool\" is not absolute.", refusal.reason)
        assertTrue(refusal.reportable)
    }

    @Test
    fun relativeWorkingDirectoryIsRefused() {
        assertEquals(
            "The working directory \"home\" is not absolute.",
            refused(parseTermuxExecute(input(workingDirectory = "home"))).reason,
        )
    }

    @Test
    fun missingExecutableIsAllowedForASessionWhichThenStartsTheLoginShell() {
        val request = accepted(parseTermuxExecute(input(dataPath = null)))
        assertNull(request.executable)
        assertNull(request.shellName)
    }

    @Test
    fun shellNameDefaultsToTheProgramFileName() {
        assertEquals("tool", accepted(parseTermuxExecute(input())).shellName)
        assertEquals("mine", accepted(parseTermuxExecute(input(shellName = "mine"))).shellName)
        assertEquals("tool", accepted(parseTermuxExecute(input(shellName = ""))).shellName)
    }

    @Test
    fun shellCreateModeDefaultsToAlwaysAndKnowsTwoValues() {
        assertEquals(TermuxShellCreateMode.ALWAYS, accepted(parseTermuxExecute(input())).shellCreateMode)
        assertEquals(TermuxShellCreateMode.ALWAYS, accepted(parseTermuxExecute(input(shellCreateMode = "always"))).shellCreateMode)
        assertEquals(
            TermuxShellCreateMode.NO_SHELL_WITH_NAME,
            accepted(parseTermuxExecute(input(shellCreateMode = "no-shell-with-name"))).shellCreateMode,
        )
    }

    @Test
    fun unsupportedShellCreateModeIsRefusedWithItsName() {
        val refusal = refused(parseTermuxExecute(input(shellCreateMode = "sometimes")))
        assertEquals("Unsupported execution command shell create mode to TermuxService: `sometimes`", refusal.reason)
        assertTrue(refusal.reportable)
    }

    @Test
    fun noShellWithNameNeedsAName() {
        val refusal = refused(parseTermuxExecute(input(dataPath = null, shellCreateMode = "no-shell-with-name")))
        assertEquals("Shell name not set but `no-shell-with-name` shell create mode passed", refusal.reason)
    }

    @Test
    fun sessionActionTakesZeroToThreeAndOtherwiseTheFirst() {
        assertEquals(0, accepted(parseTermuxExecute(input())).sessionAction)
        for (value in 0..3) {
            assertEquals(value, accepted(parseTermuxExecute(input(sessionAction = value.toString()))).sessionAction)
        }
        assertEquals(0, accepted(parseTermuxExecute(input(sessionAction = "4"))).sessionAction)
        assertEquals(0, accepted(parseTermuxExecute(input(sessionAction = "-1"))).sessionAction)
        assertEquals(0, accepted(parseTermuxExecute(input(sessionAction = "two"))).sessionAction)
    }

    @Test
    fun stdinIsKeptForAppShellsOnly() {
        assertEquals("in", accepted(parseTermuxExecute(input(background = true, stdin = "in"))).stdin)
        assertNull(accepted(parseTermuxExecute(input(stdin = "in"))).stdin)
        assertNull(accepted(parseTermuxExecute(input(background = true, stdin = ""))).stdin)
    }

    @Test
    fun labelDefaultsToTheOfficialOne() {
        assertEquals("Execution Intent Command", accepted(parseTermuxExecute(input())).commandLabel)
    }

    @Test
    fun logLevelIsAnIntegerOrNothing() {
        assertEquals(3, accepted(parseTermuxExecute(input(logLevel = "3"))).logLevel)
        assertNull(accepted(parseTermuxExecute(input(logLevel = "loud"))).logLevel)
        assertNull(accepted(parseTermuxExecute(input(logLevel = ""))).logLevel)
    }

    @Test
    fun resultDirectoryCarriesItsFormats() {
        val request = accepted(
            parseTermuxExecute(
                input(resultDirectory = "/data/data/com.termux/files/home/out").copy(
                    resultSingleFile = true,
                    resultFileBasename = "r.log",
                    resultFileOutputFormat = "%1\$s",
                    resultFileErrorFormat = "%2\$s",
                    resultFilesSuffix = ".x",
                ),
            ),
        )
        val files = request.resultFiles!!
        assertEquals("/data/data/com.termux/files/home/out", files.directory)
        assertTrue(files.singleFile)
        assertEquals("r.log", files.basename)
        assertEquals("%1\$s", files.outputFormat)
        assertEquals("%2\$s", files.errorFormat)
        assertEquals(".x", files.suffix)
        assertNull(accepted(parseTermuxExecute(input())).resultFiles)
    }

    @Test
    fun descriptionAndHelpPassThroughAndEmptyIsAbsent() {
        val request = accepted(
            parseTermuxExecute(input().copy(commandDescription = "d", commandHelp = "", pluginApiHelp = "api")),
        )
        assertEquals("d", request.commandDescription)
        assertNull(request.commandHelp)
        assertEquals("api", request.pluginApiHelp)
    }
}
