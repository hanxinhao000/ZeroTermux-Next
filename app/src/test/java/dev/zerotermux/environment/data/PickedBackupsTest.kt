package dev.zerotermux.environment.data

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.RootfsSource
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The picked-copy lifecycle: copies live under filesDir (never the purgeable cache), a copy
 * two consumers share survives until the last claim releases, and the sweep only removes
 * what no claim and no environment record still needs — an interrupted install's copy is
 * exactly what a record keeps alive across a restart.
 */
class PickedBackupsTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var filesDir: File

    @Before
    fun setUp() {
        filesDir = temporaryFolder.newFolder("files")
    }

    private fun picked(name: String): File =
        File(PickedBackups.dir(filesDir), name).apply {
            parentFile?.mkdirs()
            writeText("archive")
        }

    private fun environment(id: Long, source: File) = LinuxEnvironment(
        id = id,
        distribution = Distribution.Other,
        runtime = RuntimeKind.PRoot,
        storage = "0 MB",
        status = EnvironmentStatus.Stopped,
        rootfs = RootfsSource(
            itemId = "backup-import",
            url = "file://${source.absolutePath}",
            sha256 = "",
            size = source.length(),
            chunkSize = null,
            chunkSha256 = emptyList(),
            format = "rootfs-tar",
            compression = "none",
            distribution = "debian",
            release = "",
            installedSize = 64,
        ),
    )

    @Test
    fun pickedCopiesLiveUnderFilesDirNotCache() {
        val dir = PickedBackups.dir(filesDir)
        assertEquals(filesDir, dir.parentFile)
        assertEquals("picked-backups", dir.name)
    }

    @Test
    fun aTermuxClaimDeletesTheCopyWhenItsJobEnds() {
        val file = picked("termux.tar")
        PickedBackups.claimTermux(9, file)
        PickedBackups.sweep(filesDir, emptyList())
        assertTrue("a claimed copy must survive the sweep", file.isFile)
        PickedBackups.releaseTermux(filesDir, 9)
        assertFalse(file.exists())
    }

    @Test
    fun aSharedCopySurvivesUntilTheLastClaimReleases() {
        val file = picked("shared.tar")
        PickedBackups.claimDistro(7, file)
        PickedBackups.claimTermux(9, file)
        PickedBackups.releaseTermux(filesDir, 9)
        assertTrue("the distro install still reads the copy", file.isFile)
        PickedBackups.releaseDistro(filesDir, 7)
        assertFalse(file.exists())
    }

    @Test
    fun twoTermuxClaimsOnOneCopyReleaseIndependently() {
        val file = picked("two-termux.tar")
        PickedBackups.claimTermux(9, file)
        PickedBackups.claimTermux(10, file)
        PickedBackups.releaseTermux(filesDir, 9)
        assertTrue("the other environment's import still reads the copy", file.isFile)
        PickedBackups.releaseTermux(filesDir, 10)
        assertFalse(file.exists())
    }

    @Test
    fun theSoleClaimantQueryCountsEveryClaimOnTheCopy() {
        val solo = picked("solo.tar")
        val termuxShared = picked("termux-shared.tar")
        val distroShared = picked("distro-shared.tar")
        PickedBackups.claimDistro(1, solo)
        PickedBackups.claimDistro(2, termuxShared)
        PickedBackups.claimTermux(8, termuxShared)
        PickedBackups.claimDistro(3, distroShared)
        PickedBackups.claimDistro(4, distroShared)
        assertTrue(PickedBackups.distroIsSoleClaimant(1, solo))
        assertFalse("a Termux claim shares the copy", PickedBackups.distroIsSoleClaimant(2, termuxShared))
        assertFalse("a second distro claim shares the copy", PickedBackups.distroIsSoleClaimant(3, distroShared))
        // The claim must be this install's own: another id's, or none at all, is not sole.
        assertFalse(PickedBackups.distroIsSoleClaimant(4, solo))
        assertFalse(PickedBackups.distroIsSoleClaimant(9, solo))
        PickedBackups.releaseDistro(filesDir, 1)
        PickedBackups.releaseDistro(filesDir, 2)
        PickedBackups.releaseDistro(filesDir, 3)
        PickedBackups.releaseDistro(filesDir, 4)
        PickedBackups.releaseTermux(filesDir, 8)
    }

    @Test
    fun aReleaseOnlyDeletesCopiesInsideThePickedDir() {
        val outside = File(filesDir, "elsewhere.tar").apply { writeText("x") }
        PickedBackups.claimTermux(9, outside)
        PickedBackups.releaseTermux(filesDir, 9)
        assertTrue(outside.isFile)
    }

    @Test
    fun theSweepKeepsWhatRecordsStillNeed() {
        val orphan = picked("orphan.tar")
        // An interrupted install: the record points at the copy and nothing staged it yet.
        val needed = picked("needed.tar")
        // Staged into the download slot already: the slot's own lifecycle owns the bytes.
        val staged = picked("staged.tar")
        installArchiveFile(filesDir, 2).apply { parentFile?.mkdirs(); writeText("a") }
        PickedBackups.sweep(
            filesDir,
            listOf(environment(1, needed), environment(2, staged)),
        )
        assertFalse(orphan.exists())
        assertTrue(needed.isFile)
        assertFalse(staged.exists())
    }

    @Test
    fun theSweepKeepsClaimedCopies() {
        val claimed = picked("claimed.tar")
        PickedBackups.claimDistro(3, claimed)
        PickedBackups.sweep(filesDir, emptyList())
        assertTrue(claimed.isFile)
        PickedBackups.releaseDistro(filesDir, 3)
        assertFalse(claimed.exists())
    }
}
