package dev.zerotermux.terminal.data

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RunCommandServiceTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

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

    @Test
    fun policyIsOnlyGrantedByAnExplicitTrueInTheEnvironmentsOwnFile() {
        val home = temporaryFolder.newFolder("home")
        assertFalse("no file means not allowed", allowExternalAppsIn(home))

        val dir = File(home, ".termux").apply { mkdirs() }
        File(dir, "termux.properties").writeText("allow-external-apps = true\n")
        assertTrue(allowExternalAppsIn(home))

        File(dir, "termux.properties").writeText("allow-external-apps=TRUE\n")
        assertTrue("the value is not case sensitive, as the official reader is", allowExternalAppsIn(home))

        File(dir, "termux.properties").writeText("allow-external-apps=false\n")
        assertFalse(allowExternalAppsIn(home))

        File(dir, "termux.properties").writeText("allow-external-apps=yes\n")
        assertFalse("only true allows it", allowExternalAppsIn(home))
    }

    @Test
    fun configDirectoryIsReadWhenTheHiddenOneIsAbsent() {
        val home = temporaryFolder.newFolder("home2")
        val config = File(home, ".config/termux").apply { mkdirs() }
        File(config, "termux.properties").writeText("allow-external-apps=true\n")
        assertTrue(allowExternalAppsIn(home))
    }

    @Test
    fun symbolicLinkToThePolicyFileIsNotFollowed() {
        val home = temporaryFolder.newFolder("home3")
        val real = temporaryFolder.newFile("elsewhere.properties")
        real.writeText("allow-external-apps=true\n")
        val dir = File(home, ".termux").apply { mkdirs() }
        Files.createSymbolicLink(File(dir, "termux.properties").toPath(), real.toPath())
        assertFalse(allowExternalAppsIn(home))
    }

    @Test
    fun unreadablePolicyFileMeansNotAllowed() {
        val home = temporaryFolder.newFolder("home4")
        // A directory where the file should be: it exists, but is not a file to read.
        File(home, ".termux/termux.properties").mkdirs()
        assertFalse(allowExternalAppsIn(home))
    }
}
