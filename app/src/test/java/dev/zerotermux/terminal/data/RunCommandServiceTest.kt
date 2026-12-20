package dev.zerotermux.terminal.data

import dev.zerotermux.environment.data.GuestPathLookup
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RunCommandServiceTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val action = RunCommandIntents.ACTION
    private val files = "/data/data/com.termux/files"

    @Test
    fun wellFormedRequestHasNoProblem() {
        assertNull(runCommandProblem(action, "app-shell"))
        assertNull(runCommandProblem(action, "terminal-session"))
    }

    @Test
    fun otherActionIsRefusedWithItsName() {
        assertEquals(
            "Invalid intent action to RunCommandService: `dev.zerotermux.OTHER`",
            runCommandProblem("dev.zerotermux.OTHER", "app-shell"),
        )
        assertEquals("Invalid intent action to RunCommandService: `null`", runCommandProblem(null, "app-shell"))
    }

    @Test
    fun unknownRunnerIsRefusedWithItsName() {
        assertEquals(
            "Invalid execution command runner to RunCommandService: `bogus`",
            runCommandProblem(action, "bogus"),
        )
    }

    @Test
    fun actionIsCheckedBeforeTheRunner() {
        assertEquals("Invalid intent action to RunCommandService: `x`", runCommandProblem("x", "bogus"))
    }

    @Test
    fun missingPathMessageNamesTheExtra() {
        assertEquals(
            "Mandatory extra missing to RunCommandService: \"dev.zerotermux.RUN_COMMAND_PATH\"",
            MANDATORY_PATH_MISSING,
        )
    }

    @Test
    fun extraNamesAreTheOfficialOnesUnderThisPackage() {
        assertEquals("dev.zerotermux.RUN_COMMAND_SESSION_ACTION", RunCommandIntents.EXTRA_SESSION_ACTION)
        assertEquals("dev.zerotermux.RUN_COMMAND_SHELL_NAME", RunCommandIntents.EXTRA_SHELL_NAME)
        assertEquals("dev.zerotermux.RUN_COMMAND_SHELL_CREATE_MODE", RunCommandIntents.EXTRA_SHELL_CREATE_MODE)
        assertEquals("dev.zerotermux.RUN_COMMAND_COMMAND_DESCRIPTION", RunCommandIntents.EXTRA_COMMAND_DESCRIPTION)
        assertEquals("dev.zerotermux.RUN_COMMAND_COMMAND_HELP", RunCommandIntents.EXTRA_COMMAND_HELP)
        assertEquals("dev.zerotermux.RUN_COMMAND_RESULT_DIRECTORY", RunCommandIntents.EXTRA_RESULT_DIRECTORY)
        assertEquals("dev.zerotermux.RUN_COMMAND_RESULT_SINGLE_FILE", RunCommandIntents.EXTRA_RESULT_SINGLE_FILE)
        assertEquals("dev.zerotermux.RUN_COMMAND_RESULT_FILE_BASENAME", RunCommandIntents.EXTRA_RESULT_FILE_BASENAME)
        assertEquals("dev.zerotermux.RUN_COMMAND_RESULT_FILE_OUTPUT_FORMAT", RunCommandIntents.EXTRA_RESULT_FILE_OUTPUT_FORMAT)
        assertEquals("dev.zerotermux.RUN_COMMAND_RESULT_FILE_ERROR_FORMAT", RunCommandIntents.EXTRA_RESULT_FILE_ERROR_FORMAT)
        assertEquals("dev.zerotermux.RUN_COMMAND_RESULT_FILES_SUFFIX", RunCommandIntents.EXTRA_RESULT_FILES_SUFFIX)
        assertEquals("dev.zerotermux.RUN_COMMAND_BACKGROUND_CUSTOM_LOG_LEVEL", RunCommandIntents.EXTRA_BACKGROUND_CUSTOM_LOG_LEVEL)
        assertEquals(
            "dev.zerotermux.RUN_COMMAND_REPLACE_COMMA_ALTERNATIVE_CHARS_IN_ARGUMENTS",
            RunCommandIntents.EXTRA_REPLACE_COMMA_ALTERNATIVE_CHARS,
        )
    }

    @Test
    fun commaAlternativeBecomesACommaInEveryArgument() {
        assertEquals(listOf("a,b", "c"), replaceCommaAlternative(listOf("a\u201Ab", "c"), null))
        assertEquals(listOf("a,b", "c"), replaceCommaAlternative(listOf("a;b", "c"), ";"))
        assertNull(replaceCommaAlternative(null, null))
    }

    @Test
    fun pathsAreExpandedAndFolded() {
        assertEquals("$files/usr/bin/ls", canonicalTermuxPath("\$PREFIX/bin/ls"))
        assertEquals("$files/home", canonicalTermuxPath("~/"))
        assertEquals("$files/home/a/b", canonicalTermuxPath("~/a/./c/../b"))
        assertEquals("$files/usr", canonicalTermuxPath("\$PREFIX"))
        assertEquals("/", canonicalTermuxPath("/.."))
        assertEquals("/x", canonicalTermuxPath("x"))
        assertEquals("$files/usr/bin/sh", canonicalTermuxPath("$files//usr/bin/../bin/sh"))
    }

    private fun environment(): File = temporaryFolder.newFolder("env").also {
        File(it, "files/usr/bin").mkdirs()
        File(it, "files/home").mkdirs()
    }

    @Test
    fun missingProgramIsReportedLikeTheOfficialService() {
        val lookup = GuestPathLookup(environment())
        val error = programProblem(lookup, "$files/usr/bin/nope")
        assertEquals(150, error?.code)
        assertEquals("FileUtils Error", error?.type)
        assertEquals("The executable regular file not found at path \"$files/usr/bin/nope\".", error?.message)
    }

    @Test
    fun directoryIsNotAProgram() {
        val lookup = GuestPathLookup(environment())
        val error = programProblem(lookup, "$files/usr/bin")
        assertEquals(152, error?.code)
        assertEquals("Non-regular file found at executable file path \"$files/usr/bin\".", error?.message)
    }

    @Test
    fun programWithoutTheRunBitGetsItAndPasses() {
        val env = environment()
        val program = File(env, "files/usr/bin/tool").apply {
            writeText("#!/bin/sh\n")
            setExecutable(false, false)
        }
        assertNull(programProblem(GuestPathLookup(env), "$files/usr/bin/tool"))
        assertTrue(program.canExecute())
    }

    @Test
    fun programThroughALinkInsideTheEnvironmentPasses() {
        val env = environment()
        File(env, "files/usr/bin/real").writeText("x")
        java.nio.file.Files.createSymbolicLink(File(env, "files/usr/bin/link").toPath(), java.nio.file.Paths.get("$files/usr/bin/real"))
        assertNull(programProblem(GuestPathLookup(env), "$files/usr/bin/link"))
    }

    @Test
    fun workingDirectoryIsCreatedInsideTheEnvironment() {
        val env = environment()
        assertNull(workingDirectoryProblem(GuestPathLookup(env), "$files/home/new/dir"))
        assertTrue(File(env, "files/home/new/dir").isDirectory)
    }

    @Test
    fun workingDirectoryThatIsAFileIsRefused() {
        val env = environment()
        File(env, "files/home/file").writeText("x")
        val error = workingDirectoryProblem(GuestPathLookup(env), "$files/home/file")
        assertEquals(154, error?.code)
        assertEquals("Non-directory file found at working directory path \"$files/home/file\".", error?.message)
    }

    @Test
    fun workingDirectoryOutsideTheEnvironmentIsNotFound() {
        val error = workingDirectoryProblem(GuestPathLookup(environment()), "/sdcard/nowhere")
        assertNotNull(error)
        assertEquals(150, error?.code)
        assertFalse(error?.message.orEmpty().isEmpty())
    }
}
