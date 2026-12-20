package dev.zerotermux.terminal.data

import java.io.File
import java.util.Date
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TermuxExecutionResultTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun files(
        singleFile: Boolean = false,
        basename: String? = null,
        output: String? = null,
        error: String? = null,
        suffix: String? = null,
    ) = TermuxResultFiles("/ignored", singleFile, basename, output, error, suffix)

    @Test
    fun theOfficialErrorCodes() {
        assertEquals(-1, ERRNO_SUCCESS)
        assertEquals(0, ERRNO_CANCELLED)
        assertEquals(2, ERRNO_FAILED)
    }

    @Test
    fun successfulResultHasTheOfficialKeysTypesAndSuccessCode() {
        val fields = termuxResultFields(TermuxResultData(stdout = "out\n", stderr = "", exitCode = 0))
        assertEquals(listOf("stdout", "stdout_original_length", "stderr", "stderr_original_length", "exitCode", "err", "errmsg"), fields.keys.toList())
        assertEquals("out\n", fields["stdout"])
        assertEquals("4", fields["stdout_original_length"])
        assertEquals("", fields["stderr"])
        assertEquals("0", fields["stderr_original_length"])
        assertEquals(0, fields["exitCode"])
        assertEquals(-1, fields["err"])
        assertTrue(fields.containsKey("errmsg"))
        assertNull(fields["errmsg"])
    }

    @Test
    fun nonZeroExitIsNotAnError() {
        val fields = termuxResultFields(TermuxResultData(stdout = "", stderr = "bad\n", exitCode = 7))
        assertEquals(7, fields["exitCode"])
        assertEquals(-1, fields["err"])
        assertNull(fields["errmsg"])
    }

    @Test
    fun requestThatNeverRanHasNoExitCodeAndTheErrorText() {
        val fields = termuxResultFields(termuxFailure("it failed"))
        assertFalse(fields.containsKey("exitCode"))
        assertEquals(2, fields["err"])
        assertEquals("Error Code: `2`\nError Message:\n```\nit failed\n```\n", fields["errmsg"])
        assertEquals("", fields["stdout"])
        assertEquals("0", fields["stdout_original_length"])
    }

    @Test
    fun errorOfAnotherTypeNamesItsType() {
        val data = termuxFailureOf(TermuxResultError(150, "not found", FILE_ERROR_TYPE))
        assertEquals(
            "Error Code: `150`\nError Message (FileUtils Error):\n```\nnot found\n```\n",
            termuxResultFields(data)["errmsg"],
        )
        assertEquals(150, termuxResultFields(data)["err"])
    }

    @Test
    fun severalErrorsAreJoinedAndTheLastCodeWins() {
        val data = termuxFailure("first").withError(TermuxResultError(3, "second"))
        assertEquals(3, data.errCode)
        assertEquals(
            "Error Code: `2`\nError Message:\n```\nfirst\n```\n\nError Code: `3`\nError Message:\n```\nsecond\n```\n",
            termuxResultFields(data)["errmsg"],
        )
    }

    @Test
    fun longStdoutKeepsItsEndAndReportsTheOriginalLength() {
        val text = "a".repeat(RESULT_TRANSACTION_LIMIT) + "END"
        val fields = termuxResultFields(TermuxResultData(stdout = text, exitCode = 0))
        val cut = fields["stdout"] as String
        assertEquals(RESULT_TRANSACTION_LIMIT, cut.length)
        assertTrue(cut.endsWith("END"))
        assertEquals((RESULT_TRANSACTION_LIMIT + 3).toString(), fields["stdout_original_length"])
    }

    @Test
    fun whenBothStreamsHaveTextEachGetsHalf() {
        val half = RESULT_TRANSACTION_LIMIT / 2
        val fields = termuxResultFields(TermuxResultData(stdout = "o".repeat(half + 10), stderr = "e".repeat(half * 2), exitCode = 0))
        assertEquals(half, (fields["stdout"] as String).length)
        assertEquals(half, (fields["stderr"] as String).length)
        assertEquals((half * 2).toString(), fields["stderr_original_length"])
    }

    @Test
    fun onlyStderrMayUseTheWholeLimit() {
        val fields = termuxResultFields(TermuxResultData(stderr = "e".repeat(RESULT_TRANSACTION_LIMIT + 5), exitCode = 1))
        assertEquals(RESULT_TRANSACTION_LIMIT, (fields["stderr"] as String).length)
    }

    @Test
    fun longErrorTextKeepsItsStartCutToAQuarterOfTheLimit() {
        val fields = termuxResultFields(termuxFailure("x".repeat(RESULT_TRANSACTION_LIMIT)))
        val errmsg = fields["errmsg"] as String
        assertEquals(RESULT_TRANSACTION_LIMIT / 4, errmsg.length)
        assertTrue(errmsg.startsWith("Error Code: `2`"))
    }

    @Test
    fun truncationKeepsTextShorterThanTheLimitAndBoundaryIsExclusive() {
        assertEquals("abc", truncatedOutput("abc", 4, false))
        assertEquals("abc", truncatedOutput("abc", 3, false))
        assertEquals("cd", truncatedOutput("abcd", 2, false))
        assertEquals("ab", truncatedOutput("abcd", 2, true))
        assertNull(truncatedOutput(null, 3, false))
    }

    @Test
    fun markdownCodeFencesAreOneLongerThanTheBackticksInside() {
        assertEquals("`x`", markdownCode("x", false))
        assertEquals("``a`b``", markdownCode("a`b", false))
        assertEquals("```\nx\n```", markdownCode("x", true))
        assertEquals("`````\na``b\n`````", markdownCode("a``b", true))
        assertEquals("", markdownCode("", true))
        assertNull(markdownCode(null, true))
        assertEquals("`` `a``", markdownCode("`a", false))
    }

    // region result files

    @Test
    fun separateFilesAreWrittenWithTheErrFileLast() {
        val dir = temporaryFolder.newFolder()
        val error = writeTermuxResultFiles(
            dir, files(suffix = ".1"), TermuxResultData(stdout = "o\n", stderr = "e\n", exitCode = 4), "tool",
        )
        assertNull(error)
        assertEquals("o\n", File(dir, "stdout.1").readText())
        assertEquals("e\n", File(dir, "stderr.1").readText())
        assertEquals("4", File(dir, "exit_code.1").readText())
        assertEquals("-1", File(dir, "err.1").readText())
        assertFalse(File(dir, "errmsg.1").exists())
        assertEquals(setOf("stdout.1", "stderr.1", "exit_code.1", "err.1"), dir.list()!!.toSet())
    }

    @Test
    fun emptyStreamsAndMissingExitCodeWriteNoFile() {
        val dir = temporaryFolder.newFolder()
        writeTermuxResultFiles(dir, files(), termuxFailure("nope"), "tool")
        assertEquals(setOf("errmsg", "err"), dir.list()!!.toSet())
        assertEquals("2", File(dir, "err").readText())
        assertEquals("Error Code: `2`\nError Message:\n```\nnope\n```\n", File(dir, "errmsg").readText())
    }

    @Test
    fun suffixWithASlashIsRefused() {
        val dir = temporaryFolder.newFolder()
        val error = writeTermuxResultFiles(dir, files(suffix = "a/b"), TermuxResultData(exitCode = 0), "tool")
        assertEquals(101, error?.code)
        assertEquals("ResultSender Error", error?.type)
        assertEquals("The result files suffix \"a/b\" contains forward slashes \"/\".", error?.message)
        assertEquals(0, dir.list()!!.size)
    }

    @Test
    fun singleFileDefaultFormatsFollowTheOfficialOnes() {
        val dir = temporaryFolder.newFolder()
        writeTermuxResultFiles(dir, files(singleFile = true, basename = "ok"), TermuxResultData(stdout = "hi\n", exitCode = 0), "tool")
        assertEquals("hi\n\n", File(dir, "ok").readText())
        writeTermuxResultFiles(dir, files(singleFile = true, basename = "exit"), TermuxResultData(stdout = "hi", exitCode = 2), "tool")
        assertEquals("hi\n\n\n\nexit_code=`2`\n", File(dir, "exit").readText())
        writeTermuxResultFiles(dir, files(singleFile = true, basename = "both"), TermuxResultData(stdout = "o", stderr = "e", exitCode = 0), "tool")
        assertEquals("stdout=\n```\no\n```\n\n\n\nstderr=\n```\ne\n```\n\n\n\nexit_code=`0`\n", File(dir, "both").readText())
        writeTermuxResultFiles(dir, files(singleFile = true, basename = "bad"), termuxFailure("why"), "tool")
        val text = File(dir, "bad").readText()
        assertTrue(text.startsWith("err=`2`\n\n\n\nerrmsg=\n``````\nError Code: `2`"))
        assertTrue(text.endsWith("\n\n\n\nexit_code=\n"))
    }

    @Test
    fun singleFileUsesTheCallersFormatsWithTheOfficialArguments() {
        val dir = temporaryFolder.newFolder()
        writeTermuxResultFiles(
            dir, files(singleFile = true, basename = "out", output = "[%1\$s|%2\$s|%3\$s]"),
            TermuxResultData(stdout = "o", stderr = "e", exitCode = 5), "tool",
        )
        assertEquals("[o|e|5]", File(dir, "out").readText())
        writeTermuxResultFiles(
            dir, files(singleFile = true, basename = "err", error = "%1\$d/%3\$s/%5\$s"),
            termuxFailure("why").copy(stdout = "O", exitCode = 9), "tool",
        )
        assertEquals("2/O/9", File(dir, "err").readText())
    }

    @Test
    fun singleFileWithoutABasenameIsNamedAfterTheProgramAndTheTime() {
        val dir = temporaryFolder.newFolder()
        writeTermuxResultFiles(dir, files(singleFile = true), TermuxResultData(stdout = "x", exitCode = 0), "tool", Date(0))
        val names = dir.list()!!.toList()
        assertEquals(1, names.size)
        assertTrue(names[0], Regex("tool-\\d{4}\\.\\d{2}\\.\\d{2}_\\d{2}\\.\\d{2}\\.\\d{2}\\.\\d{3}\\.log").matches(names[0]))
    }

    @Test
    fun singleFileBasenameWithASlashIsRefused() {
        val dir = temporaryFolder.newFolder()
        val error = writeTermuxResultFiles(dir, files(singleFile = true, basename = "a/b"), TermuxResultData(exitCode = 0), "tool")
        assertEquals(100, error?.code)
        assertEquals("The result file basename \"a/b\" is null, empty or contains forward slashes \"/\".", error?.message)
    }

    @Test
    fun brokenFormatIsAnErrorNotACrash() {
        val dir = temporaryFolder.newFolder()
        val output = writeTermuxResultFiles(
            dir, files(singleFile = true, basename = "o", output = "%9\$s"), TermuxResultData(exitCode = 0), "tool",
        )
        assertEquals(103, output?.code)
        val failure = writeTermuxResultFiles(
            dir, files(singleFile = true, basename = "e", error = "%d%d%d%d%d%d%d"), termuxFailure("x"), "tool",
        )
        assertEquals(102, failure?.code)
        assertFalse(File(dir, "o").exists())
        assertFalse(File(dir, "e").exists())
    }

    @Test
    fun resultDirectoryInsideTheEnvironmentIsCreated() {
        val env = temporaryFolder.newFolder()
        File(env, "files/home").mkdirs()
        val lookup = dev.zerotermux.environment.data.GuestPathLookup(env)
        val (dir, error) = resultDirectory(lookup, "/data/data/com.termux/files/home/out/deep")
        assertNull(error)
        assertTrue(dir!!.isDirectory)
    }

    @Test
    fun resultDirectoryThatIsAFileIsRefusedWithItsPathAppended() {
        val env = temporaryFolder.newFolder()
        File(env, "files/home").mkdirs()
        File(env, "files/home/f").writeText("x")
        val (dir, error) = resultDirectory(
            dev.zerotermux.environment.data.GuestPathLookup(env), "/data/data/com.termux/files/home/f",
        )
        assertNull(dir)
        assertEquals(154, error?.code)
        assertTrue(error!!.message.endsWith("\nResult Directory Absolute Path: \"/data/data/com.termux/files/home/f\""))
    }

    @Test
    fun resultDirectoryOutsideTheEnvironmentMustExist() {
        val (dir, error) = resultDirectory(
            dev.zerotermux.environment.data.GuestPathLookup(temporaryFolder.newFolder()), "/no/such/place/for/results",
        )
        assertNull(dir)
        assertNotNull(error)
        assertEquals(150, error?.code)
    }

    // endregion
}
