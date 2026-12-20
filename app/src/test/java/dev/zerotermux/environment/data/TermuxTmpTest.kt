package dev.zerotermux.environment.data

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

class TermuxTmpTest {
    private lateinit var filesDir: File
    private lateinit var tmp: File

    @Before
    fun setUp() {
        filesDir = Files.createTempDirectory("termux-tmp").toFile()
        tmp = File(filesDir, "environments/3/files/usr/tmp").apply { mkdirs() }
        File(tmp, "a.txt").writeText("x")
        File(tmp, "dir/inner").mkdirs()
        File(tmp, "dir/inner/b.txt").writeText("y")
    }

    @After
    fun tearDown() {
        filesDir.deleteRecursively()
    }

    private fun setDays(value: String) {
        File(filesDir, "environments/3/files/home/.termux").mkdirs()
        File(filesDir, "environments/3/files/home/.termux/termux.properties")
            .writeText("delete-tmpdir-files-older-than-x-days-on-exit=$value\n")
    }

    @Test
    fun theDefaultClearsTheDirectoryAndKeepsIt() {
        assertEquals(TmpClear.Cleared, clearTermuxTmpDir(filesDir, 3))
        assertTrue(tmp.isDirectory)
        assertEquals(0, tmp.listFiles()!!.size)
    }

    @Test
    fun negativeKeepsEverything() {
        setDays("-1")
        assertEquals(TmpClear.KeptByProperty, clearTermuxTmpDir(filesDir, 3))
        assertTrue(File(tmp, "a.txt").exists())
    }

    @Test
    fun zeroAndPositiveValuesBothClearEverything() {
        for (days in listOf("0", "1", "100000")) {
            File(tmp, "a.txt").writeText("x")
            setDays(days)
            assertEquals(days, TmpClear.Cleared, clearTermuxTmpDir(filesDir, 3))
            assertEquals(days, 0, tmp.listFiles()!!.size)
        }
    }

    @Test
    fun anInvalidValueFallsBackToTheDefaultOfClearing() {
        setDays("soon")
        assertEquals(TmpClear.Cleared, clearTermuxTmpDir(filesDir, 3))
    }

    @Test
    fun aMissingDirectoryIsNotCreated() {
        tmp.deleteRecursively()
        assertEquals(TmpClear.NoDirectory, clearTermuxTmpDir(filesDir, 3))
        assertFalse(tmp.exists())
        assertEquals(TmpClear.NoDirectory, clearTermuxTmpDir(filesDir, 99))
    }

    @Test
    fun aSymlinkedDirectoryIsTheUsersOptOutAndIsLeftAlone() {
        val elsewhere = File(filesDir, "elsewhere").apply { mkdirs() }
        File(elsewhere, "keep.txt").writeText("keep")
        tmp.deleteRecursively()
        assumeTrue(runCatching { Files.createSymbolicLink(tmp.toPath(), elsewhere.toPath()) }.isSuccess)
        assertEquals(TmpClear.NoDirectory, clearTermuxTmpDir(filesDir, 3))
        assertTrue(File(elsewhere, "keep.txt").exists())
    }

    @Test
    fun linksInsideAreRemovedWithoutTouchingTheirTargets() {
        val outside = File(filesDir, "outside").apply { mkdirs() }
        File(outside, "keep.txt").writeText("keep")
        assumeTrue(runCatching { Files.createSymbolicLink(File(tmp, "link").toPath(), outside.toPath()) }.isSuccess)
        assertEquals(TmpClear.Cleared, clearTermuxTmpDir(filesDir, 3))
        assertEquals(0, tmp.listFiles()!!.size)
        assertTrue(File(outside, "keep.txt").exists())
    }
}
