package dev.zerotermux.environment

import dev.zerotermux.common.deleteTree
import dev.zerotermux.environment.data.TermuxInstaller
import dev.zerotermux.environment.data.termuxEnvDir
import dev.zerotermux.environment.data.toRootfsInstall
import dev.zerotermux.runtime.data.TermuxBootstrap
import java.io.File
import java.nio.file.FileSystems
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The bundled Termux install: the archive comes from the injected bundledArchive copy —
 * never a network fetch — is verified against the pinned SHA-256, unpacked into the
 * environment's own environments/<id> directory and finished by the second stage. Every
 * environment installs independently.
 */
class TermuxInstallTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var filesDir: File
    private var zipCounter = 0

    @Before
    fun setUp() {
        filesDir = temporaryFolder.newFolder("files")
    }

    private fun assumePosix() {
        assumeTrue(
            "POSIX file attributes are required for symlinks and permissions",
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
        )
    }

    /** A minimal but valid bootstrap zip: SYMLINKS.txt, one executable and the second stage. */
    private fun bootstrapZip(): File {
        val file = File(temporaryFolder.root, "bootstrap-src-${zipCounter++}.zip")
        ZipOutputStream(file.outputStream()).use { zip ->
            fun entry(name: String, content: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            entry("SYMLINKS.txt", "bin/real-tool\u2190bin/tool\n")
            entry("bin/real-tool", "#!/bin/sh\necho ok\n")
            entry(TermuxBootstrap.SECOND_STAGE_SCRIPT, "#!/bin/sh\n")
        }
        return file
    }

    /** A release whose pinned checksum matches [zip], so verify() passes it. */
    private fun releaseFor(zip: File) = TermuxBootstrap.parseRelease(
        """{"version":"test-1","files":{"aarch64":{"url":"https://example.com/bootstrap-aarch64.zip","sha256":"${TermuxBootstrap.sha256Hex(zip)}"}}}""",
    )!!

    /** A release pinning a checksum no fixture zip has, so verify() always fails. */
    private fun wrongRelease() = TermuxBootstrap.parseRelease(
        """{"version":"test-1","files":{"aarch64":{"url":"https://example.com/bootstrap-aarch64.zip","sha256":"${"0".repeat(64)}"}}}""",
    )!!

    private class Fixture(
        val installer: TermuxInstaller,
        val archiveCalls: MutableList<TermuxBootstrap.Archive>,
        val secondStageCalls: MutableList<Long>,
    )

    private fun fixture(
        zip: File = bootstrapZip(),
        rel: TermuxBootstrap.Release? = releaseFor(zip),
        abi: String? = "aarch64",
        bundledArchive: (suspend (TermuxBootstrap.Archive, File) -> Boolean)? = null,
        secondStageResult: (Long) -> Boolean = { true },
    ): Fixture {
        val archiveCalls = mutableListOf<TermuxBootstrap.Archive>()
        val secondStageCalls = mutableListOf<Long>()
        val copyArchive = bundledArchive ?: { _, target ->
            zip.copyTo(target, overwrite = true)
            true
        }
        val installer = TermuxInstaller(
            filesDir = filesDir,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            release = { rel },
            abi = abi,
            bundledArchive = { archive, target ->
                archiveCalls += archive
                copyArchive(archive, target)
            },
            secondStage = { id ->
                secondStageCalls += id
                secondStageResult(id)
            },
            dispatcher = Dispatchers.Unconfined,
        )
        return Fixture(installer, archiveCalls, secondStageCalls)
    }

    @Test
    fun installCopiesVerifiesExtractsAndMarksSecondStage() {
        assumePosix()
        val fixture = fixture()
        fixture.installer.install(7)

        assertEquals(TermuxInstaller.State.Installed, fixture.installer.stateOf(7))
        val envDir = termuxEnvDir(filesDir, 7)
        assertTrue(File(envDir, "usr/bin/real-tool").isFile)
        assertTrue(java.nio.file.Files.isSymbolicLink(File(envDir, "usr/bin/tool").toPath()))
        assertEquals(listOf(7L), fixture.secondStageCalls)
        assertEquals("test-1", File(envDir, "termux/second-stage.done").readText())
        assertFalse(File(envDir, "termux/bootstrap-aarch64.zip").exists())
        // Nothing landed at the files root: the environment owns its whole directory.
        assertFalse(File(filesDir, "usr").exists())
    }

    @Test
    fun installIsIdempotentPerEnvironment() {
        assumePosix()
        val fixture = fixture()
        fixture.installer.install(7)
        fixture.installer.install(7)
        assertEquals(TermuxInstaller.State.Installed, fixture.installer.stateOf(7))
        assertEquals(1, fixture.archiveCalls.size)
        assertEquals(1, fixture.secondStageCalls.size)
    }

    @Test
    fun installNeedsNoNetworkAndMissingReleaseOrAbiFails() {
        // There is no network path left to fail: with no release or no matching archive
        // the install simply cannot start.
        val noRelease = fixture(rel = null)
        noRelease.installer.install(7)
        assertTrue(noRelease.installer.stateOf(7) is TermuxInstaller.State.Failed)

        val noAbi = fixture(abi = "arm")
        noAbi.installer.install(7)
        assertTrue(noAbi.installer.stateOf(7) is TermuxInstaller.State.Failed)
    }

    @Test
    fun missingBundledArchiveFailsWithoutTouchingDisk() {
        val fixture = fixture(bundledArchive = { _, _ -> false })
        fixture.installer.install(7)
        val state = fixture.installer.stateOf(7)
        assertTrue(state is TermuxInstaller.State.Failed)
        val failed = state as TermuxInstaller.State.Failed
        assertEquals(EnvironmentFailure.Install.Files, failed.reason)
        assertEquals(TermuxInstaller.Phase.Install, failed.phase)
        assertEquals(
            "Files:Install",
            File(termuxEnvDir(filesDir, 7), "termux/.install-failed").readText(),
        )
        assertFalse(File(termuxEnvDir(filesDir, 7), "usr").exists())
    }

    @Test
    fun checksumMismatchFailsAsVerify() {
        val fixture = fixture(rel = wrongRelease())
        fixture.installer.install(7)
        val state = fixture.installer.stateOf(7)
        assertTrue(state is TermuxInstaller.State.Failed)
        val failed = state as TermuxInstaller.State.Failed
        assertEquals(EnvironmentFailure.Install.Verify, failed.reason)
        assertEquals(TermuxInstaller.Phase.Install, failed.phase)
        assertFalse(File(termuxEnvDir(filesDir, 7), "usr").exists())
    }

    @Test
    fun secondStageFailureKeepsPrefixAndRetriesOnlySecondStage() {
        assumePosix()
        var stageResult = false
        val fixture = fixture(secondStageResult = { stageResult })
        fixture.installer.install(7)
        val failed = fixture.installer.stateOf(7) as TermuxInstaller.State.Failed
        assertEquals(TermuxInstaller.Phase.SecondStage, failed.phase)
        assertEquals(
            "Files:SecondStage",
            File(termuxEnvDir(filesDir, 7), "termux/.install-failed").readText(),
        )
        assertTrue(File(termuxEnvDir(filesDir, 7), "usr/bin/real-tool").isFile) // prefix stays
        stageResult = true
        fixture.installer.install(7)
        assertEquals(TermuxInstaller.State.Installed, fixture.installer.stateOf(7))
        // The second attempt reused the unpacked prefix: the archive was copied once.
        assertEquals(1, fixture.archiveCalls.size)
        assertEquals(2, fixture.secondStageCalls.size)
    }

    @Test
    fun failurePhaseIsWrittenIntoTheMarkerAndReadBackAfterRestart() {
        assumePosix()
        // The second stage fails: .install-failed records the phase it died in, and a
        // fresh installer over the same files — the restarted process — reads the same
        // Failed(reason, phase) back.
        var stageResult = false
        val fixture = fixture(secondStageResult = { stageResult })
        fixture.installer.install(7)
        val failed = fixture.installer.stateOf(7) as TermuxInstaller.State.Failed
        assertEquals(TermuxInstaller.Phase.SecondStage, failed.phase)
        assertEquals(failed, fixture().installer.stateOf(7))
    }

    @Test
    fun singleSegmentFailureMarkerReadsIdleAndFailsInstall() {
        // The pre-phase marker shape — a bare reason like "Files" — is not reason:phase:
        // the card reads idle, and install() fails the run on the same read instead of
        // deleting the marker as if it never existed.
        val stateDir = File(termuxEnvDir(filesDir, 7), "termux")
        stateDir.mkdirs()
        File(stateDir, ".install-failed").writeText("Files")
        val fixture = fixture()

        assertEquals(TermuxInstaller.State.Idle, fixture.installer.stateOf(7))
        fixture.installer.install(7)

        val failed = fixture.installer.stateOf(7) as TermuxInstaller.State.Failed
        assertEquals(EnvironmentFailure.Install.Files, failed.reason)
        assertEquals(TermuxInstaller.Phase.Install, failed.phase)
        // The corrupt marker was replaced by an honest record of this failure.
        assertEquals("Files:Install", File(stateDir, ".install-failed").readText())
        assertEquals(failed, fixture().installer.stateOf(7))
    }

    @Test
    fun malformedInterruptedMarkerReadsIdleAndFailsInstall() {
        // `.installing` must name a real phase; anything else is a corrupt marker.
        val stateDir = File(termuxEnvDir(filesDir, 7), "termux")
        stateDir.mkdirs()
        File(stateDir, ".installing").writeText("NotAPhase")
        val fixture = fixture()

        assertEquals(TermuxInstaller.State.Idle, fixture.installer.stateOf(7))
        fixture.installer.install(7)

        val failed = fixture.installer.stateOf(7) as TermuxInstaller.State.Failed
        assertEquals(EnvironmentFailure.Install.Files, failed.reason)
        assertEquals(TermuxInstaller.Phase.Install, failed.phase)
        assertEquals(failed, fixture().installer.stateOf(7))
    }

    @Test
    fun termuxStatesMapOntoTheSharedInstallValues() {
        assertEquals(RootfsInstall.Idle, TermuxInstaller.State.Idle.toRootfsInstall())
        assertEquals(
            RootfsInstall.Installing(RootfsInstall.Phase.Unpack),
            TermuxInstaller.State.Installing(TermuxInstaller.Phase.Install).toRootfsInstall(),
        )
        assertEquals(
            RootfsInstall.Installing(RootfsInstall.Phase.Setup),
            TermuxInstaller.State.Installing(TermuxInstaller.Phase.SecondStage).toRootfsInstall(),
        )
        assertEquals(
            RootfsInstall.Interrupted(RootfsInstall.Phase.Unpack),
            TermuxInstaller.State.Interrupted(TermuxInstaller.Phase.Install).toRootfsInstall(),
        )
        assertEquals(
            RootfsInstall.Interrupted(RootfsInstall.Phase.Setup),
            TermuxInstaller.State.Interrupted(TermuxInstaller.Phase.SecondStage).toRootfsInstall(),
        )
        assertEquals(
            RootfsInstall.Failed(EnvironmentFailure.Install.Verify, RootfsInstall.Phase.Setup),
            TermuxInstaller.State.Failed(
                EnvironmentFailure.Install.Verify,
                TermuxInstaller.Phase.SecondStage,
            ).toRootfsInstall(),
        )
        assertEquals(RootfsInstall.Installed, TermuxInstaller.State.Installed.toRootfsInstall())
    }

    @Test
    fun homeAndTcacheExistBeforeThePrefixCanLaunch() {
        assumePosix()
        // An install killed between the prefix rename and the directory creation must not
        // leave a prefix whose binds point at missing directories: install() recreates them.
        val envDir = termuxEnvDir(filesDir, 7)
        File(envDir, "usr").mkdirs()
        File(envDir, "termux").mkdirs()
        File(envDir, "termux/second-stage.done").writeText("test-1")
        val fixture = fixture()
        fixture.installer.install(7)
        assertEquals(TermuxInstaller.State.Installed, fixture.installer.stateOf(7))
        assertTrue(File(envDir, "home").isDirectory)
        assertTrue(File(envDir, "tcache").isDirectory)
        assertTrue(fixture.archiveCalls.isEmpty())
    }

    @Test
    fun installKilledMidwayReadsAsInterruptedAndResumes() {
        assumePosix()
        // A bundledArchive copy that never returns stands in for the process being killed
        // mid-install: the job stays parked here, but a new installer has no memory of it.
        val killed = fixture(
            bundledArchive = { _, _ -> awaitCancellation() },
        )
        killed.installer.install(7)
        assertTrue(File(termuxEnvDir(filesDir, 7), "termux/.installing").isFile)

        // No .install-failed was written, so the restart reads the run as interrupted
        // and install() — the path resumeInstalls uses — finishes what is missing.
        val restarted = fixture()
        assertEquals(
            TermuxInstaller.State.Interrupted(TermuxInstaller.Phase.Install),
            restarted.installer.stateOf(7),
        )
        restarted.installer.install(7)
        assertEquals(TermuxInstaller.State.Installed, restarted.installer.stateOf(7))
        assertEquals(1, restarted.secondStageCalls.size)
    }

    @Test
    fun cancelStopsTheInstallAndReturnsToIdle() {
        val copyStarted = CountDownLatch(1)
        val fixture = fixture(
            bundledArchive = { _, _ ->
                copyStarted.countDown()
                awaitCancellation()
            },
        )
        fixture.installer.install(7)
        assertTrue(copyStarted.await(5, TimeUnit.SECONDS))
        runBlocking { fixture.installer.cancelAndWait(7) }
        assertEquals(TermuxInstaller.State.Idle, fixture.installer.stateOf(7))
        assertEquals(0, fixture.installer.activeJobs.value)
    }

    @Test
    fun environmentsInstallIntoTheirOwnDirectories() {
        assumePosix()
        val zip = bootstrapZip()
        val installer = TermuxInstaller(
            filesDir = filesDir,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            release = { releaseFor(zip) },
            abi = "aarch64",
            bundledArchive = { _, target -> zip.copyTo(target, overwrite = true); true },
            secondStage = { true },
            dispatcher = Dispatchers.Unconfined,
        )
        installer.install(7)
        installer.install(8)
        assertEquals(TermuxInstaller.State.Installed, installer.stateOf(7))
        assertEquals(TermuxInstaller.State.Installed, installer.stateOf(8))
        assertTrue(File(termuxEnvDir(filesDir, 7), "usr/bin/real-tool").isFile)
        assertTrue(File(termuxEnvDir(filesDir, 8), "usr/bin/real-tool").isFile)
        // Deleting one environment's directory leaves the other's install intact.
        deleteTree(termuxEnvDir(filesDir, 7).toPath())
        assertFalse(installer.installed(7))
        assertTrue(installer.installed(8))
        assertEquals(TermuxInstaller.State.Installed, installer.stateOf(8))
    }

    @Test
    fun markRestoredMarksInstalledWithoutUnpacking() {
        val fixture = fixture()
        fixture.installer.markRestored(7)
        assertEquals(TermuxInstaller.State.Installed, fixture.installer.stateOf(7))
        fixture.installer.install(7)
        assertTrue(fixture.archiveCalls.isEmpty())
        assertTrue(fixture.secondStageCalls.isEmpty())
    }

    @Test
    fun unwritableSecondStageMarkerFailsTheInstall() {
        assumePosix()
        // A directory where the marker file belongs makes its write fail; the install
        // must report Failed, not Installed over a prefix whose second stage is unproven.
        File(termuxEnvDir(filesDir, 7), "termux/second-stage.done").mkdirs()
        val fixture = fixture()
        fixture.installer.install(7)

        val state = fixture.installer.stateOf(7)
        assertTrue(state is TermuxInstaller.State.Failed)
        val failed = state as TermuxInstaller.State.Failed
        assertEquals(EnvironmentFailure.Install.Files, failed.reason)
        // The marker write threw after the second stage ran, so the recorded phase is SecondStage.
        assertEquals(TermuxInstaller.Phase.SecondStage, failed.phase)
        // A fresh installer reads the recorded failure too, not a half-installed prefix.
        assertEquals(failed, fixture().installer.stateOf(7))
    }
}
