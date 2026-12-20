package dev.zerotermux.environment

import dev.zerotermux.common.deleteTree
import dev.zerotermux.download.DownloadResult
import dev.zerotermux.download.NetworkState
import dev.zerotermux.environment.data.OFFLINE_INSTALL_LIMIT_MS
import dev.zerotermux.environment.data.STALLED_DOWNLOAD_LIMIT_MS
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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
 * The Termux install: the archive comes from the injected fetch — the same downloader
 * seam the catalog path uses — or from a file installFromFile stages, is verified against
 * the pinned SHA-256, unpacked into the environment's own environments/<id> directory and
 * finished by the second stage. Every environment installs independently.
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
            entry("SYMLINKS.txt", "bin/real-tool←bin/tool\n")
            entry("bin/real-tool", "#!/bin/sh\necho ok\n")
            entry(TermuxBootstrap.SECOND_STAGE_SCRIPT, "#!/bin/sh\n")
        }
        return file
    }

    /** A release whose pinned checksum matches [zip], so verify() passes it. */
    private fun releaseFor(zip: File, version: String = "test-1") = TermuxBootstrap.parseRelease(
        """{"version":"$version","files":{"aarch64":{"url":"https://example.com/bootstrap-aarch64.zip","sha256":"${TermuxBootstrap.sha256Hex(zip)}"}}}""",
    )!!

    /** A release pinning a checksum no fixture zip has, so verify() always fails. */
    private fun wrongRelease() = TermuxBootstrap.parseRelease(
        """{"version":"test-1","files":{"aarch64":{"url":"https://example.com/bootstrap-aarch64.zip","sha256":"${"0".repeat(64)}"}}}""",
    )!!

    private class Fixture(
        val installer: TermuxInstaller,
        val fetchCalls: MutableList<BootstrapSource>,
        val secondStageCalls: MutableList<Long>,
    )

    private fun fixture(
        zip: File = bootstrapZip(),
        rel: TermuxBootstrap.Release? = releaseFor(zip),
        packageSources: List<BootstrapSource>? = listOf(
            BootstrapSource(
                url = "bootstrap/bootstrap-aarch64.zip",
                sha256 = rel?.archive?.sha256 ?: "0".repeat(64),
                size = zip.length(),
                chunkSize = null,
                chunkSha256 = emptyList(),
            ),
        ),
        fetchResult: (suspend (BootstrapSource, File, (Long, Long) -> Unit) -> DownloadResult)? = null,
        secondStageResult: (Long) -> Boolean = { true },
        networkState: StateFlow<NetworkState>? = null,
        offlinePauseLimitMs: Long = OFFLINE_INSTALL_LIMIT_MS,
        stalledDownloadLimitMs: Long = STALLED_DOWNLOAD_LIMIT_MS,
    ): Fixture {
        val fetchCalls = mutableListOf<BootstrapSource>()
        val secondStageCalls = mutableListOf<Long>()
        val installer = TermuxInstaller(
            filesDir = filesDir,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            release = { rel },
            bootstrapPackages = { packageSources },
            fetch = { source, target, onProgress ->
                fetchCalls += source
                fetchResult?.invoke(source, target, onProgress) ?: run {
                    target.parentFile?.mkdirs()
                    zip.copyTo(target, overwrite = true)
                    onProgress(target.length(), target.length())
                    DownloadResult.Success(target, singleConnectionFallback = false)
                }
            },
            networkState = networkState,
            secondStage = { id ->
                secondStageCalls += id
                secondStageResult(id)
            },
            dispatcher = Dispatchers.Unconfined,
            offlinePauseLimitMs = offlinePauseLimitMs,
            stalledDownloadLimitMs = stalledDownloadLimitMs,
        )
        return Fixture(installer, fetchCalls, secondStageCalls)
    }

    private fun stagedZip(id: Long = 7) =
        File(termuxEnvDir(filesDir, id), "termux/bootstrap-aarch64.zip")

    @Test
    fun installDownloadsVerifiesExtractsAndMarksSecondStage() {
        assumePosix()
        val fixture = fixture()
        fixture.installer.install(7)

        assertEquals(TermuxInstaller.State.Installed, fixture.installer.stateOf(7))
        assertEquals(1, fixture.fetchCalls.size)
        val envDir = termuxEnvDir(filesDir, 7)
        assertTrue(File(envDir, "files/usr/bin/real-tool").isFile)
        assertTrue(java.nio.file.Files.isSymbolicLink(File(envDir, "files/usr/bin/tool").toPath()))
        assertEquals(listOf(7L), fixture.secondStageCalls)
        assertEquals("test-1", File(envDir, "termux/second-stage.done").readText())
        assertFalse(stagedZip().exists())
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
        assertEquals(1, fixture.fetchCalls.size)
        assertEquals(1, fixture.secondStageCalls.size)
    }

    @Test
    fun missingReleaseFailsBeforeAnyDownload() {
        val fixture = fixture(rel = null)
        fixture.installer.install(7)
        assertTrue(fixture.installer.stateOf(7) is TermuxInstaller.State.Failed)
        assertTrue(fixture.fetchCalls.isEmpty())
    }

    @Test
    fun missingCatalogPackageFailsAsFilesWithoutTouchingDisk() {
        val fixture = fixture(packageSources = null)
        fixture.installer.install(7)
        val state = fixture.installer.stateOf(7)
        assertTrue(state is TermuxInstaller.State.Failed)
        val failed = state as TermuxInstaller.State.Failed
        assertEquals(EnvironmentFailure.Install.Files, failed.reason)
        assertEquals(TermuxInstaller.Phase.Download, failed.phase)
        assertEquals(
            "Files:Download",
            File(termuxEnvDir(filesDir, 7), "termux/.install-failed").readText(),
        )
        assertFalse(File(termuxEnvDir(filesDir, 7), "usr").exists())
        assertTrue(fixture.fetchCalls.isEmpty())
    }

    @Test
    fun selectsMatchingBootstrapPackageFromMultipleCatalogEntries() {
        assumePosix()
        val zip = bootstrapZip()
        val rel = releaseFor(zip)
        val newer = BootstrapSource(
            url = "bootstrap/newer-aarch64.zip",
            sha256 = "b".repeat(64),
            size = 1234L,
            chunkSize = null,
            chunkSha256 = emptyList(),
        )
        val matching = BootstrapSource(
            url = "bootstrap/pinned-aarch64.zip",
            sha256 = rel.archive.sha256,
            size = zip.length(),
            chunkSize = null,
            chunkSha256 = emptyList(),
        )
        val fixture = fixture(zip = zip, rel = rel, packageSources = listOf(newer, matching))
        fixture.installer.install(7)

        assertEquals(TermuxInstaller.State.Installed, fixture.installer.stateOf(7))
        assertEquals(listOf(matching), fixture.fetchCalls)
    }

    @Test
    fun mismatchedBootstrapPackagesFailAsAppUpdateRequired() {
        val zip = bootstrapZip()
        val rel = releaseFor(zip)
        val newerOnly = BootstrapSource(
            url = "bootstrap/newer-aarch64.zip",
            sha256 = "b".repeat(64),
            size = 1234L,
            chunkSize = null,
            chunkSha256 = emptyList(),
        )
        val fixture = fixture(zip = zip, rel = rel, packageSources = listOf(newerOnly))
        fixture.installer.install(7)

        val failed = fixture.installer.stateOf(7) as TermuxInstaller.State.Failed
        assertEquals(EnvironmentFailure.Install.AppUpdateRequired, failed.reason)
        assertEquals(TermuxInstaller.Phase.Download, failed.phase)
        assertEquals(
            "AppUpdateRequired:Download",
            File(termuxEnvDir(filesDir, 7), "termux/.install-failed").readText(),
        )
        assertFalse(File(termuxEnvDir(filesDir, 7), "usr").exists())
        assertTrue(fixture.fetchCalls.isEmpty())
    }

    @Test
    fun offlineNetworkFailsAsNoNetworkWithoutFetching() {
        val network = MutableStateFlow(NetworkState(available = false, networkId = "none"))
        val fixture = fixture(networkState = network)
        fixture.installer.install(7)
        val failed = fixture.installer.stateOf(7) as TermuxInstaller.State.Failed
        assertEquals(EnvironmentFailure.Install.NoNetwork, failed.reason)
        assertEquals(TermuxInstaller.Phase.Download, failed.phase)
        assertTrue(fixture.fetchCalls.isEmpty())
    }

    @Test
    fun offlineNetworkWithoutCatalogPackageFailsAsNoNetwork() {
        val network = MutableStateFlow(NetworkState(available = false, networkId = "none"))
        val fixture = fixture(packageSources = null, networkState = network)
        fixture.installer.install(7)
        val failed = fixture.installer.stateOf(7) as TermuxInstaller.State.Failed
        assertEquals(EnvironmentFailure.Install.NoNetwork, failed.reason)
        assertEquals(TermuxInstaller.Phase.Download, failed.phase)
        assertTrue(fixture.fetchCalls.isEmpty())
    }

    @Test
    fun downloadIoErrorFailsAsDownload() {
        val fixture = fixture(
            fetchResult = { _, _, _ -> DownloadResult.IoError("no route to host") },
        )
        fixture.installer.install(7)
        val failed = fixture.installer.stateOf(7) as TermuxInstaller.State.Failed
        assertEquals(EnvironmentFailure.Install.Download, failed.reason)
        assertEquals(TermuxInstaller.Phase.Download, failed.phase)
        assertEquals("Download:Download",
            File(termuxEnvDir(filesDir, 7), "termux/.install-failed").readText())
    }

    @Test
    fun downloadChecksumMismatchFailsAsVerifyAndDropsResidue() {
        val fixture = fixture(
            fetchResult = { _, target, _ ->
                target.parentFile?.mkdirs()
                target.writeText("forged")
                File(target.parentFile, target.name + ".part").writeText("partial")
                File(target.parentFile, target.name + ".part.json").writeText("{}")
                DownloadResult.ChecksumMismatch(expectedSha256 = "a".repeat(64), actualSha256 = "b".repeat(64))
            },
        )
        fixture.installer.install(7)
        val failed = fixture.installer.stateOf(7) as TermuxInstaller.State.Failed
        assertEquals(EnvironmentFailure.Install.Verify, failed.reason)
        assertEquals(TermuxInstaller.Phase.Download, failed.phase)
        val stateDir = termuxEnvDir(filesDir, 7).resolve("termux")
        assertFalse(File(stateDir, "bootstrap-aarch64.zip").exists())
        assertFalse(File(stateDir, "bootstrap-aarch64.zip.part").exists())
        assertFalse(File(stateDir, "bootstrap-aarch64.zip.part.json").exists())
    }

    @Test
    fun downloadInsufficientSpaceFailsAsSpace() {
        val fixture = fixture(
            fetchResult = { _, _, _ ->
                DownloadResult.InsufficientSpace(requiredBytes = 100, availableBytes = 10)
            },
        )
        fixture.installer.install(7)
        val failed = fixture.installer.stateOf(7) as TermuxInstaller.State.Failed
        assertEquals(EnvironmentFailure.Install.Space, failed.reason)
        assertEquals(TermuxInstaller.Phase.Download, failed.phase)
    }

    @Test
    fun stagedArchiveVerifiesAgainstTheRegistry() {
        assumePosix()
        // Whatever produced the staged zip — a finished download, an imported file or a
        // previous attempt's leftover — the pinned release decides whether it unpacks.
        val fixture = fixture(rel = wrongRelease())
        fixture.installer.install(7)
        val failed = fixture.installer.stateOf(7) as TermuxInstaller.State.Failed
        assertEquals(EnvironmentFailure.Install.Verify, failed.reason)
        assertEquals(TermuxInstaller.Phase.Download, failed.phase)
        assertFalse(File(termuxEnvDir(filesDir, 7), "usr").exists())
        // The untrusted archive is gone, so a retry downloads instead of re-reading it.
        assertFalse(stagedZip().exists())
    }

    @Test
    fun existingStagedArchiveSkipsTheDownload() {
        assumePosix()
        stagedZip().parentFile?.mkdirs()
        bootstrapZip().copyTo(stagedZip(), overwrite = true)
        // The fixture's release pins this same zip's checksum.
        val fixture = fixture(zip = stagedZip())
        fixture.installer.install(7)
        assertEquals(TermuxInstaller.State.Installed, fixture.installer.stateOf(7))
        assertTrue(fixture.fetchCalls.isEmpty())
        assertEquals(1, fixture.secondStageCalls.size)
    }

    @Test
    fun installFromFileStagesVerifiesAndInstallsWithoutFetching() {
        assumePosix()
        // The picked file is the same bytes the release pins; each bootstrapZip() carries
        // fresh timestamps, so the fixture and the pick must share one instance.
        val zip = bootstrapZip()
        val fixture = fixture(zip = zip)
        fixture.installer.installFromFile(7, zip)

        assertEquals(TermuxInstaller.State.Installed, fixture.installer.stateOf(7))
        assertTrue(fixture.fetchCalls.isEmpty())
        assertEquals(1, fixture.secondStageCalls.size)
        assertTrue(File(termuxEnvDir(filesDir, 7), "files/usr/bin/real-tool").isFile)
        assertFalse(stagedZip().exists())
    }

    @Test
    fun installFromFileWithMismatchedArchiveFailsAsVerify() {
        assumePosix()
        val fixture = fixture()
        // Any bytes other than the pinned release fail verification — a plain file is
        // enough; the shape check belongs to the import probe, not the installer.
        val foreign = File(temporaryFolder.root, "foreign.bin")
        foreign.writeText("not the bootstrap")
        fixture.installer.installFromFile(7, foreign)

        val failed = fixture.installer.stateOf(7) as TermuxInstaller.State.Failed
        assertEquals(EnvironmentFailure.Install.Verify, failed.reason)
        assertEquals(TermuxInstaller.Phase.Download, failed.phase)
        assertFalse(File(termuxEnvDir(filesDir, 7), "usr").exists())
        assertFalse(stagedZip().exists())
        assertTrue(fixture.fetchCalls.isEmpty())
    }

    @Test
    fun installFromFileMissingFailsAsFiles() {
        val fixture = fixture()
        fixture.installer.installFromFile(7, File(temporaryFolder.root, "gone.zip"))
        val failed = fixture.installer.stateOf(7) as TermuxInstaller.State.Failed
        assertEquals(EnvironmentFailure.Install.Files, failed.reason)
        assertEquals(TermuxInstaller.Phase.Download, failed.phase)
        assertTrue(fixture.fetchCalls.isEmpty())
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
        assertTrue(File(termuxEnvDir(filesDir, 7), "files/usr/bin/real-tool").isFile) // prefix stays
        stageResult = true
        fixture.installer.install(7)
        assertEquals(TermuxInstaller.State.Installed, fixture.installer.stateOf(7))
        // The second attempt reused the unpacked prefix: the archive was fetched once.
        assertEquals(1, fixture.fetchCalls.size)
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
        assertEquals(TermuxInstaller.Phase.Download, failed.phase)
        // The corrupt marker was replaced by an honest record of this failure.
        assertEquals("Files:Download", File(stateDir, ".install-failed").readText())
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
        assertEquals(TermuxInstaller.Phase.Download, failed.phase)
        assertEquals(failed, fixture().installer.stateOf(7))
    }

    @Test
    fun termuxStatesMapOntoTheSharedInstallValues() {
        assertEquals(RootfsInstall.Idle, TermuxInstaller.State.Idle.toRootfsInstall())
        assertEquals(
            RootfsInstall.Installing(RootfsInstall.Phase.Download, downloadedBytes = 5, totalBytes = 10),
            TermuxInstaller.State.Installing(TermuxInstaller.Phase.Download, 5, 10).toRootfsInstall(),
        )
        assertEquals(
            RootfsInstall.Installing(RootfsInstall.Phase.Unpack),
            TermuxInstaller.State.Installing(TermuxInstaller.Phase.Install).toRootfsInstall(),
        )
        assertEquals(
            RootfsInstall.Installing(RootfsInstall.Phase.Setup),
            TermuxInstaller.State.Installing(TermuxInstaller.Phase.SecondStage).toRootfsInstall(),
        )
        assertEquals(
            RootfsInstall.Interrupted(RootfsInstall.Phase.Download),
            TermuxInstaller.State.Interrupted(TermuxInstaller.Phase.Download).toRootfsInstall(),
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
        File(envDir, "files/usr").mkdirs()
        File(envDir, "termux").mkdirs()
        File(envDir, "termux/second-stage.done").writeText("test-1")
        val fixture = fixture()
        fixture.installer.install(7)
        assertEquals(TermuxInstaller.State.Installed, fixture.installer.stateOf(7))
        assertTrue(File(envDir, "files/home").isDirectory)
        assertTrue(File(envDir, "tcache").isDirectory)
        assertTrue(fixture.fetchCalls.isEmpty())
    }

    @Test
    fun installKilledMidwayReadsAsInterruptedAndResumes() {
        assumePosix()
        // A fetch that never returns stands in for the process being killed mid-download:
        // the job stays parked here, but a new installer has no memory of it.
        val killed = fixture(
            fetchResult = { _, _, _ -> awaitCancellation() },
        )
        killed.installer.install(7)
        assertTrue(File(termuxEnvDir(filesDir, 7), "termux/.installing").isFile)

        // No .install-failed was written, so the restart reads the run as interrupted
        // and install() — the path resumeInstalls uses — finishes what is missing.
        val restarted = fixture()
        assertEquals(
            TermuxInstaller.State.Interrupted(TermuxInstaller.Phase.Download),
            restarted.installer.stateOf(7),
        )
        restarted.installer.install(7)
        assertEquals(TermuxInstaller.State.Installed, restarted.installer.stateOf(7))
        assertEquals(1, restarted.secondStageCalls.size)
    }

    @Test
    fun cancelStopsTheInstallAndReturnsToIdle() {
        val fetchStarted = CountDownLatch(1)
        val fixture = fixture(
            fetchResult = { _, _, _ ->
                fetchStarted.countDown()
                awaitCancellation()
            },
        )
        fixture.installer.install(7)
        assertTrue(fetchStarted.await(5, TimeUnit.SECONDS))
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
            bootstrapPackages = {
                listOf(
                    BootstrapSource(
                        url = "bootstrap/bootstrap-aarch64.zip",
                        sha256 = TermuxBootstrap.sha256Hex(zip),
                        size = zip.length(),
                        chunkSize = null,
                        chunkSha256 = emptyList(),
                    ),
                )
            },
            fetch = { _, target, _ ->
                zip.copyTo(target, overwrite = true)
                DownloadResult.Success(target, singleConnectionFallback = false)
            },
            networkState = null,
            secondStage = { true },
            dispatcher = Dispatchers.Unconfined,
        )
        installer.install(7)
        installer.install(8)
        assertEquals(TermuxInstaller.State.Installed, installer.stateOf(7))
        assertEquals(TermuxInstaller.State.Installed, installer.stateOf(8))
        assertTrue(File(termuxEnvDir(filesDir, 7), "files/usr/bin/real-tool").isFile)
        assertTrue(File(termuxEnvDir(filesDir, 8), "files/usr/bin/real-tool").isFile)
        // Deleting one environment's directory leaves the other's install intact.
        deleteTree(termuxEnvDir(filesDir, 7).toPath())
        assertFalse(installer.installed(7))
        assertTrue(installer.installed(8))
        assertEquals(TermuxInstaller.State.Installed, installer.stateOf(8))
    }

    @Test
    fun secondStageMarkerSurvivesABootstrapVersionBump() {
        assumePosix()
        // The marker records that the second stage ran; the version it names is only
        // informational. A bootstrap update must not rerun the stage on environments
        // that already finished it — the script lives inside the unpacked prefix and
        // cannot change under it.
        val first = fixture()
        first.installer.install(7)
        assertEquals(TermuxInstaller.State.Installed, first.installer.stateOf(7))

        // A fresh installer over the same filesDir whose registry now reports a
        // different version: the environment still reads Installed and install()
        // is a no-op.
        val bumpedZip = bootstrapZip()
        val bumped = fixture(zip = bumpedZip, rel = releaseFor(bumpedZip, version = "test-2"))
        assertEquals(TermuxInstaller.State.Installed, bumped.installer.stateOf(7))
        bumped.installer.install(7)
        assertTrue(bumped.secondStageCalls.isEmpty())
        assertTrue(bumped.fetchCalls.isEmpty())
    }

    @Test
    fun markRestoredMarksInstalledWithoutUnpacking() {
        val fixture = fixture()
        fixture.installer.markRestored(7)
        assertEquals(TermuxInstaller.State.Installed, fixture.installer.stateOf(7))
        fixture.installer.install(7)
        assertTrue(fixture.fetchCalls.isEmpty())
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

    @Test
    fun deletingPrefixLeftoverIsReplacedByAFreshInstall() {
        assumePosix()
        // markDeleting renames usr to usr.deleting before the delete; a kill mid-delete
        // leaves that residue, which must not read as the live prefix — install()
        // sweeps it and unpacks a fresh one.
        val envDir = termuxEnvDir(filesDir, 7)
        File(envDir, "usr.deleting/bin").mkdirs()
        File(envDir, "usr.deleting/bin/stale").writeText("half-deleted")
        File(envDir, "termux").mkdirs()
        File(envDir, "termux/second-stage.done").writeText("test-1")
        val fixture = fixture()
        fixture.installer.install(7)
        assertEquals(TermuxInstaller.State.Installed, fixture.installer.stateOf(7))
        assertTrue(File(envDir, "files/usr/bin/real-tool").isFile)
        assertFalse("the dead prefix residue is swept", File(envDir, "usr.deleting").exists())
    }

    @Test
    fun offlinePastTheLimitCancelsTheDownload() = runBlocking {
        val network = MutableStateFlow(NetworkState(available = true, networkId = "wifi"))
        val fixture = fixture(
            networkState = network,
            offlinePauseLimitMs = 200,
            fetchResult = { _, _, _ -> awaitCancellation() },
        )
        fixture.installer.install(7)
        // Let the job reach the download phase, then cut the network: past the limit the
        // install must stop on its own instead of holding the foreground service forever.
        val installingDeadline = System.currentTimeMillis() + 10_000
        while (fixture.installer.stateOf(7) !is TermuxInstaller.State.Installing &&
            System.currentTimeMillis() < installingDeadline
        ) {
            Thread.sleep(10)
        }
        network.value = NetworkState(available = false, networkId = "none")
        // stateOf reads Idle as soon as cancel() lands; the job's own finally still
        // needs a moment to drop the active count, so both are awaited together.
        val idleDeadline = System.currentTimeMillis() + 10_000
        while ((fixture.installer.stateOf(7) !is TermuxInstaller.State.Idle ||
                fixture.installer.activeJobs.value != 0) &&
            System.currentTimeMillis() < idleDeadline
        ) {
            Thread.sleep(10)
        }
        assertEquals(TermuxInstaller.State.Idle, fixture.installer.stateOf(7))
        assertEquals(0, fixture.installer.activeJobs.value)
    }

    @Test
    fun stalledDownloadIsCancelledWhileNetworkStaysUp() = runBlocking {
        val network = MutableStateFlow(NetworkState(available = true, networkId = "wifi"))
        val fixture = fixture(
            networkState = network,
            stalledDownloadLimitMs = 200,
            fetchResult = { _, _, onProgress ->
                // The network reports available the whole time; the download simply
                // never delivers another byte — the half-connected Wi-Fi the offline
                // watcher cannot see. Past the stall limit the install must stop.
                onProgress(100, 1000)
                awaitCancellation()
            },
        )
        fixture.installer.install(7)
        val idleDeadline = System.currentTimeMillis() + 10_000
        while ((fixture.installer.stateOf(7) !is TermuxInstaller.State.Idle ||
                fixture.installer.activeJobs.value != 0) &&
            System.currentTimeMillis() < idleDeadline
        ) {
            Thread.sleep(10)
        }
        assertEquals(TermuxInstaller.State.Idle, fixture.installer.stateOf(7))
        assertEquals(0, fixture.installer.activeJobs.value)
    }
}
