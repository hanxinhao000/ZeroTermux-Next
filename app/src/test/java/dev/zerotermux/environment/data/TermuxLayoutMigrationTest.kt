package dev.zerotermux.environment.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission

/** The move of usr, home and apps into the environment's files directory (doc/runtime.md). */
class TermuxLayoutMigrationTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun oldEnvironment(filesDir: File, id: Int): File {
        val envDir = File(filesDir, "environments/$id")
        File(envDir, "usr/bin").mkdirs()
        File(envDir, "usr/bin/bash").writeText("bash")
        File(envDir, "home/docs").mkdirs()
        File(envDir, "home/docs/note").writeText("note")
        File(envDir, "apps/com.termux/termux-am").mkdirs()
        File(envDir, "tcache").mkdirs()
        File(envDir, "termux").mkdirs()
        File(envDir, ".root-used").writeText("")
        return envDir
    }

    @Test
    fun anOldEnvironmentMovesItsThreeTreesAndKeepsItsOwnStateOutside() {
        val filesDir = temporaryFolder.newFolder("files")
        val envDir = oldEnvironment(filesDir, 4)

        assertEquals(emptyList<Long>(), migrateTermuxLayouts(filesDir))

        assertEquals("bash", File(envDir, "files/usr/bin/bash").readText())
        assertEquals("note", File(envDir, "files/home/docs/note").readText())
        assertTrue(File(envDir, "files/apps/com.termux/termux-am").isDirectory)
        for (name in listOf("usr", "home", "apps")) assertFalse(name, File(envDir, name).exists())
        // The app's own state does not enter the guest's directory.
        for (name in listOf("tcache", "termux", ".root-used")) {
            assertTrue(name, File(envDir, name).exists())
            assertFalse(name, File(envDir, "files/$name").exists())
        }
        assertEquals(listOf("apps", "home", "usr"), File(envDir, "files").list()!!.sorted())
    }

    @Test
    fun runningItAgainChangesNothing() {
        val filesDir = temporaryFolder.newFolder("files")
        val envDir = oldEnvironment(filesDir, 4)
        migrateTermuxLayouts(filesDir)
        assertEquals(emptyList<Long>(), migrateTermuxLayouts(filesDir))
        assertEquals("bash", File(envDir, "files/usr/bin/bash").readText())
        assertEquals(listOf("apps", "home", "usr"), File(envDir, "files").list()!!.sorted())
    }

    @Test
    fun aMoveKilledAfterTheFirstRenameIsFinishedByTheNextRun() {
        val filesDir = temporaryFolder.newFolder("files")
        val envDir = oldEnvironment(filesDir, 4)
        // What the first rename left: usr moved, home and apps still behind.
        File(envDir, "files").mkdirs()
        assertTrue(File(envDir, "usr").renameTo(File(envDir, "files/usr")))

        migrateTermuxLayouts(filesDir)

        assertEquals("bash", File(envDir, "files/usr/bin/bash").readText())
        assertEquals("note", File(envDir, "files/home/docs/note").readText())
        assertFalse(File(envDir, "home").exists())
        assertFalse(File(envDir, "apps").exists())
    }

    @Test
    fun aMoveKilledBeforeUsrMovedIsFinishedToo() {
        val filesDir = temporaryFolder.newFolder("files")
        val envDir = oldEnvironment(filesDir, 4)
        File(envDir, "files").mkdirs()
        assertTrue(File(envDir, "home").renameTo(File(envDir, "files/home")))

        migrateTermuxLayouts(filesDir)

        assertEquals("bash", File(envDir, "files/usr/bin/bash").readText())
        assertEquals("note", File(envDir, "files/home/docs/note").readText())
    }

    @Test
    fun treesRootMadeUnreadableStillMoveBecauseOnlyTheTopDirectoryIsRenamed() {
        assumeTrue(File("/bin/sh").canExecute())
        val filesDir = temporaryFolder.newFolder("files")
        val envDir = oldEnvironment(filesDir, 4)
        // What root can leave inside: directories the app has no permission on at all.
        val locked = File(envDir, "usr/bin/locked").apply { mkdirs() }
        File(locked, "x").writeText("x")
        Files.setPosixFilePermissions(locked.toPath(), emptySet<PosixFilePermission>())
        try {
            assertEquals(emptyList<Long>(), migrateTermuxLayouts(filesDir))
            assertTrue(File(envDir, "files/usr/bin/locked").exists())
            assertFalse(File(envDir, "usr").exists())
        } finally {
            Files.setPosixFilePermissions(
                File(envDir, "files/usr/bin/locked").toPath(),
                PosixFilePermission.values().toSet().filter { it.name.startsWith("OWNER") }.toSet(),
            )
        }
    }

    @Test
    fun aRootfsEnvironmentIsLeftAlone() {
        val filesDir = temporaryFolder.newFolder("files")
        val envDir = File(filesDir, "environments/5")
        File(envDir, "rootfs/usr/bin").mkdirs()
        File(envDir, "rootfs/home").mkdirs()

        migrateTermuxLayouts(filesDir)

        assertTrue(File(envDir, "rootfs/usr/bin").isDirectory)
        assertFalse(File(envDir, "files").exists())
    }

    @Test
    fun anEnvironmentAlreadyInTheNewLayoutIsLeftAlone() {
        val filesDir = temporaryFolder.newFolder("files")
        val envDir = File(filesDir, "environments/6")
        File(envDir, "files/usr/bin").mkdirs()
        File(envDir, "files/home").mkdirs()
        File(envDir, "tcache").mkdirs()

        assertEquals(emptyList<Long>(), migrateTermuxLayouts(filesDir))

        assertEquals(listOf("home", "usr"), File(envDir, "files").list()!!.sorted())
    }

    @Test
    fun aTreeThatAlreadyHasADestinationIsNotOverwritten() {
        val filesDir = temporaryFolder.newFolder("files")
        val envDir = oldEnvironment(filesDir, 4)
        File(envDir, "files/home").mkdirs()
        File(envDir, "files/home/new").writeText("new")

        migrateTermuxLayouts(filesDir)

        assertTrue(File(envDir, "files/home/new").exists())
        assertTrue("the stale tree stays for a person to look at", File(envDir, "home/docs/note").exists())
        assertEquals("bash", File(envDir, "files/usr/bin/bash").readText())
    }

    @Test
    fun theDefaultLinksOfTheFilesDirectoryAreNotMistakenForAnOldLayout() {
        val filesDir = temporaryFolder.newFolder("files")
        val envDir = File(filesDir, "environments/4")
        File(envDir, "files/usr/bin").mkdirs()
        // `files/usr` of the app's files directory links to the default environment's prefix.
        Files.createSymbolicLink(File(filesDir, "usr").toPath(), File(envDir, "files/usr").toPath())

        migrateTermuxFiles(filesDir, 4)

        assertTrue(Files.isSymbolicLink(File(filesDir, "usr").toPath()))
        assertFalse(File(envDir, "usr").exists())
    }

    @Test
    fun migratedEnvironmentsLaunchFromTheHelpersPaths() {
        val filesDir = temporaryFolder.newFolder("files")
        oldEnvironment(filesDir, 4)
        migrateTermuxLayouts(filesDir)
        assertTrue(File(termuxPrefixDir(filesDir, 4), "bin/bash").isFile)
        assertTrue(File(termuxHomeDir(filesDir, 4), "docs/note").isFile)
        assertTrue(File(termuxAppsDir(filesDir, 4), "com.termux/termux-am").isDirectory)
        assertEquals(File(filesDir, "environments/4/files"), termuxFilesDir(filesDir, 4))
    }
}
