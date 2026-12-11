package dev.zerotermux.environment.data

import dev.zerotermux.download.DownloadRequest
import dev.zerotermux.download.DownloadResult
import dev.zerotermux.download.DownloadSite
import dev.zerotermux.download.NetworkState
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentFailure
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RootfsInstall
import dev.zerotermux.environment.RootfsSource
import dev.zerotermux.environment.UnpackFailure
import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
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
 * The installer's contract: download, unpack and setup run in order, every failure maps onto the
 * environment card's [EnvironmentFailure.Install] reasons with the phase it died in, a finished
 * rootfs on disk is never re-downloaded, deterministic failures wait for an explicit retry,
 * and an install killed mid-run reads Interrupted and resumes through install().
 */
class RootfsInstallerTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var filesDir: File
    private val network = MutableStateFlow(NetworkState(available = true, networkId = "wifi"))
    private var fetchCalls = 0
    private var unpackCalls = 0
    private var setupCalls = 0
    private var serviceCalls = 0
    private var fetchResult: (suspend (File, (Long, Long) -> Unit) -> DownloadResult)? = null
    private var unpackResult: RootfsUnpack.Result? = null

    @Before
    fun setUp() {
        filesDir = temporaryFolder.newFolder("files")
    }

    private fun installer(
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        offlinePauseLimitMs: Long = OFFLINE_INSTALL_LIMIT_MS,
        stalledDownloadLimitMs: Long = STALLED_DOWNLOAD_LIMIT_MS,
    ) =
        RootfsInstaller(
            filesDir = filesDir,
            scope = scope,
            networkState = network,
            offlinePauseLimitMs = offlinePauseLimitMs,
            stalledDownloadLimitMs = stalledDownloadLimitMs,
            fetch = { _, target, onProgress ->
                fetchCalls++
                fetchResult?.invoke(target, onProgress) ?: run {
                    target.parentFile?.mkdirs()
                    target.writeText("archive-bytes")
                    onProgress(target.length(), target.length())
                    DownloadResult.Success(target, singleConnectionFallback = false)
                }
            },
            unpack = { _, staging, _, _, _, onBytes ->
                unpackCalls++
                unpackResult ?: run {
                    staging.mkdirs()
                    File(staging, "bin").mkdirs()
                    File(staging, "bin/sh").writeText("#!/bin/sh\n")
                    onBytes(12)
                    RootfsUnpack.Result.Success(files = 1)
                }
            },
            setup = { rootfs, _ ->
                setupCalls++
                File(rootfs, "etc").mkdirs()
                File(rootfs, "etc/resolv.conf").writeText("nameserver 8.8.8.8\n")
                File(rootfs, "etc/hosts").writeText("127.0.0.1\tlocalhost\n")
            },
            startService = { serviceCalls++ },
        )

    private fun source(installedSize: Long = 64) = RootfsSource(
        itemId = "debian-trixie",
        url = "rootfs/debian-trixie-rootfs.tar.xz",
        sha256 = "a".repeat(64),
        size = 128,
        chunkSize = null,
        chunkSha256 = emptyList(),
        format = "rootfs-tar",
        compression = "xz",
        distribution = "debian",
        release = "trixie",
        installedSize = installedSize,
    )

    private fun environment(id: Long = 42, installedSize: Long = 64) = LinuxEnvironment(
        id = id,
        distribution = Distribution.Other,
        runtime = RuntimeKind.PRoot,
        storage = "0 MB",
        status = EnvironmentStatus.Stopped,
        rootfs = source(installedSize),
    )

    private fun rootfsDir(id: Long) = File(filesDir, "environments/$id/rootfs")
    private fun envDir(id: Long) = File(filesDir, "environments/$id")

    /** A backup-import environment: its source is the app-owned picked copy on disk. */
    private fun localEnvironment(id: Long = 42, archive: File, size: Long = archive.length()) =
        LinuxEnvironment(
            id = id,
            distribution = Distribution.Other,
            runtime = RuntimeKind.PRoot,
            storage = "0 MB",
            status = EnvironmentStatus.Stopped,
            rootfs = source().copy(
                url = "file://${archive.absolutePath}",
                sha256 = "",
                size = size,
            ),
        )

    private fun pickedArchive(name: String = "picked-1.tar", content: String = "archive-bytes"): File =
        File(PickedBackups.dir(filesDir), name).apply {
            parentFile?.mkdirs()
            writeText(content)
        }

    @Test
    fun installDownloadsUnpacksAndSetsUp() = runBlocking {
        val installer = installer()
        val env = environment()
        installer.install(env)
        // install() launches on the installer scope; wait for the terminal state.
        val deadline = System.currentTimeMillis() + 10_000
        while (installer.stateOf(env.id) !is RootfsInstall.Installed &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(10)
        }
        assertEquals(RootfsInstall.Installed, installer.stateOf(env.id))
        assertTrue(rootfsDir(env.id).isDirectory)
        assertTrue(File(rootfsDir(env.id), "bin/sh").isFile)
        assertTrue(File(rootfsDir(env.id), "etc/resolv.conf").isFile)
        assertEquals(1, fetchCalls)
        assertEquals(1, unpackCalls)
        assertEquals(1, setupCalls)
        assertEquals(1, serviceCalls)
        // The archive and staging are gone once the rootfs is complete.
        assertFalse(File(envDir(env.id), "download").exists())
        assertFalse(File(envDir(env.id), "rootfs.tmp").exists())
    }

    @Test
    fun finishedRootfsIsNeverDownloadedAgain() = runBlocking {
        val installer = installer()
        val env = environment()
        installer.install(env)
        val deadline = System.currentTimeMillis() + 10_000
        while (installer.stateOf(env.id) !is RootfsInstall.Installed &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(10)
        }
        installer.install(env)
        installer.install(env)
        assertEquals(1, fetchCalls)
        assertEquals(RootfsInstall.Installed, installer.stateOf(env.id))
    }

    @Test
    fun downloadFailureMapsToCardReasonAndRetries() = runBlocking {
        val installer = installer()
        val env = environment()
        fetchResult = { _, _ -> DownloadResult.IoError("boom") }
        installer.install(env)
        val deadline = System.currentTimeMillis() + 10_000
        while (installer.stateOf(env.id) !is RootfsInstall.Failed &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(10)
        }
        assertEquals(
            RootfsInstall.Failed(EnvironmentFailure.Install.Download, RootfsInstall.Phase.Download),
            installer.stateOf(env.id),
        )
        assertEquals(0, unpackCalls)
        // Even a transient failure is recorded on disk: a fresh installer reports it.
        assertEquals(
            RootfsInstall.Failed(EnvironmentFailure.Install.Download, RootfsInstall.Phase.Download),
            installer().stateOf(env.id),
        )
        // A retry is an explicit install() and runs the whole pipeline again.
        fetchResult = null
        installer.install(env)
        val deadline2 = System.currentTimeMillis() + 10_000
        while (installer.stateOf(env.id) !is RootfsInstall.Installed &&
            System.currentTimeMillis() < deadline2
        ) {
            Thread.sleep(10)
        }
        assertEquals(RootfsInstall.Installed, installer.stateOf(env.id))
        assertEquals(2, fetchCalls)
    }

    @Test
    fun noNetworkFailsBeforeAnyFetch() = runBlocking {
        val installer = installer()
        network.value = NetworkState(available = false, networkId = "none")
        val env = environment()
        installer.install(env)
        val deadline = System.currentTimeMillis() + 10_000
        while (installer.stateOf(env.id) !is RootfsInstall.Failed &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(10)
        }
        assertEquals(
            RootfsInstall.Failed(EnvironmentFailure.Install.NoNetwork, RootfsInstall.Phase.Download),
            installer.stateOf(env.id),
        )
        assertEquals(0, fetchCalls)
    }

    @Test
    fun checksumMismatchDropsTheArchiveAndWaitsForRetry() = runBlocking {
        val installer = installer()
        val env = environment()
        fetchResult = { _, _ -> DownloadResult.ChecksumMismatch("a", "b") }
        installer.install(env)
        val deadline = System.currentTimeMillis() + 10_000
        while (installer.stateOf(env.id) !is RootfsInstall.Failed &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(10)
        }
        assertEquals(
            RootfsInstall.Failed(EnvironmentFailure.Install.Verify, RootfsInstall.Phase.Download),
            installer.stateOf(env.id),
        )
        // The failure marker carries the reason, phase and kind, so a restarted
        // installer — with no in-memory state — reports the same failure instead of
        // "not installed", and nothing retries on its own.
        assertEquals("Verify:Download:", File(envDir(env.id), ".install-failed").readText())
        val calls = fetchCalls
        val services = serviceCalls
        val restarted = installer()
        assertEquals(
            RootfsInstall.Failed(EnvironmentFailure.Install.Verify, RootfsInstall.Phase.Download),
            restarted.stateOf(env.id),
        )
        assertEquals(calls, fetchCalls)
        assertEquals(services, serviceCalls)
    }

    @Test
    fun downloadCleanupNeverFollowsSymlinks() = runBlocking {
        assumeTrue(
            "symlinks need a POSIX filesystem",
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
        )
        val installer = installer()
        val env = environment()
        // A leftover download tree can hold a link planted by an earlier run; cleaning it up
        // must remove the link, never the files it points at outside the environment.
        val outside = temporaryFolder.newFolder("outside")
        val sentinel = File(outside, "keep.txt").apply { writeText("not ours") }
        val download = File(envDir(env.id), "download").apply { mkdirs() }
        Files.createSymbolicLink(File(download, "escape").toPath(), outside.toPath())
        fetchResult = { _, _ -> DownloadResult.ChecksumMismatch("a", "b") }
        installer.install(env)
        val deadline = System.currentTimeMillis() + 10_000
        while (installer.stateOf(env.id) !is RootfsInstall.Failed &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(10)
        }
        assertEquals(
            RootfsInstall.Failed(EnvironmentFailure.Install.Verify, RootfsInstall.Phase.Download),
            installer.stateOf(env.id),
        )
        assertTrue("cleanup followed the link out of the tree", sentinel.isFile)
        assertFalse(File(download, "escape").exists())
    }

    @Test
    fun unsafeArchiveIsDeterministicFailure() = runBlocking {
        val installer = installer()
        val env = environment()
        unpackResult = RootfsUnpack.Result.Failure(UnpackFailure.Unsafe, entry = "bin/../x")
        installer.install(env)
        val deadline = System.currentTimeMillis() + 10_000
        while (installer.stateOf(env.id) !is RootfsInstall.Failed &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(10)
        }
        assertEquals(
            RootfsInstall.Failed(
                EnvironmentFailure.Install.Files,
                RootfsInstall.Phase.Unpack,
                unpackFailure = UnpackFailure.Unsafe,
            ),
            installer.stateOf(env.id),
        )
        assertFalse(rootfsDir(env.id).isDirectory)
        // The kind rides the marker's third field, so a restarted installer reports it too.
        assertEquals("Files:Unpack:Unsafe", File(envDir(env.id), ".install-failed").readText())
        assertEquals(
            RootfsInstall.Failed(
                EnvironmentFailure.Install.Files,
                RootfsInstall.Phase.Unpack,
                unpackFailure = UnpackFailure.Unsafe,
            ),
            installer().stateOf(env.id),
        )
    }

    @Test
    fun malformedFailureMarkersReadAsNoRecord() {
        val installer = installer()
        val env = environment()
        val marker = File(envDir(env.id), ".install-failed")
        marker.parentFile?.mkdirs()
        // The two-field format predates the kind field and this build never shipped it;
        // an unknown kind name is just as unreadable. Both read as no record, so the
        // environment waits for an explicit install() instead of reporting a guess.
        marker.writeText("Verify:Download")
        assertEquals(RootfsInstall.Idle, installer.stateOf(env.id))
        marker.writeText("Files:Unpack:NotAKind")
        assertEquals(RootfsInstall.Idle, installer.stateOf(env.id))
    }

    @Test
    fun installKilledMidwayReadsAsInterruptedAndResumes() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val installer = installer(scope)
        val env = environment()
        // A fetch that never returns stands in for the process being killed mid-install:
        // the job keeps running here, but a new installer has no memory of it — exactly
        // what a restart leaves behind.
        fetchResult = { _, _ -> awaitCancellation() }
        installer.install(env)
        val markerDeadline = System.currentTimeMillis() + 10_000
        while (!File(envDir(env.id), ".installing").isFile &&
            System.currentTimeMillis() < markerDeadline
        ) {
            Thread.sleep(10)
        }
        assertTrue(File(envDir(env.id), ".installing").isFile)

        // No .install-failed was written, so the restart reads the run as interrupted —
        // not failed — and install() picks it up where it stopped.
        val restarted = installer()
        assertEquals(
            RootfsInstall.Interrupted(RootfsInstall.Phase.Download),
            restarted.stateOf(env.id),
        )

        fetchResult = null
        restarted.install(env)
        val deadline = System.currentTimeMillis() + 10_000
        while (restarted.stateOf(env.id) !is RootfsInstall.Installed &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(10)
        }
        assertEquals(RootfsInstall.Installed, restarted.stateOf(env.id))
        installer.cancelAndWait(env.id)
    }

    @Test
    fun installKilledDuringUnpackResumesWithoutDownloadingAgain() = runBlocking {
        var hangUnpack = true
        val unpackStarted = java.util.concurrent.CountDownLatch(1)
        val installer = RootfsInstaller(
            filesDir = filesDir,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            networkState = network,
            fetch = { _, target, onProgress ->
                fetchCalls++
                target.parentFile?.mkdirs()
                target.writeText("archive-bytes")
                onProgress(target.length(), target.length())
                DownloadResult.Success(target, singleConnectionFallback = false)
            },
            unpack = { _, _, _, _, _, _ ->
                if (hangUnpack) {
                    unpackStarted.countDown()
                    awaitCancellation()
                } else {
                    RootfsUnpack.Result.Success(files = 1)
                }
            },
            setup = { rootfs, _ ->
                setupCalls++
                File(rootfs, "etc").mkdirs()
                File(rootfs, "etc/resolv.conf").writeText("nameserver 8.8.8.8\n")
                File(rootfs, "etc/hosts").writeText("127.0.0.1\tlocalhost\n")
            },
            startService = {},
        )
        val env = environment()
        installer.install(env)
        // Wait until the unpack call itself is parked: the phase marker lands a few calls
        // before it, and releasing hangUnpack inside that gap would let this install
        // finish alongside the resumed one.
        assertTrue(unpackStarted.await(10, java.util.concurrent.TimeUnit.SECONDS))
        // The unpack phase marker is what a kill during unpack leaves behind.
        val marker = File(envDir(env.id), ".installing")
        assertEquals("Unpack", marker.readText())
        assertTrue(File(envDir(env.id), "download/rootfs").isFile)

        hangUnpack = false
        // A fresh installer — the restarted process — reads Interrupted and resumes:
        // the finished archive on disk means no second download.
        val restarted = installer()
        assertEquals(
            RootfsInstall.Interrupted(RootfsInstall.Phase.Unpack),
            restarted.stateOf(env.id),
        )
        restarted.install(env)
        val deadline = System.currentTimeMillis() + 10_000
        while (restarted.stateOf(env.id) !is RootfsInstall.Installed &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(10)
        }
        assertEquals(RootfsInstall.Installed, restarted.stateOf(env.id))
        // One fetch (the killed run's) and one unpack (the resumed run's): the archive
        // was kept, so the resume did not download again.
        assertEquals(1, fetchCalls)
        assertEquals(1, unpackCalls)
        assertEquals(1, setupCalls)
        installer.cancelAndWait(env.id)
    }

    @Test
    fun installKilledDuringSetupRerunsOnlySetup() = runBlocking {
        var hangSetup = true
        val setupStarted = java.util.concurrent.CountDownLatch(1)
        val installer = RootfsInstaller(
            filesDir = filesDir,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            networkState = network,
            fetch = { _, target, onProgress ->
                fetchCalls++
                target.parentFile?.mkdirs()
                target.writeText("archive-bytes")
                onProgress(target.length(), target.length())
                DownloadResult.Success(target, singleConnectionFallback = false)
            },
            unpack = { _, staging, _, _, _, onBytes ->
                unpackCalls++
                staging.mkdirs()
                File(staging, "bin").mkdirs()
                File(staging, "bin/sh").writeText("#!/bin/sh\n")
                onBytes(12)
                RootfsUnpack.Result.Success(files = 1)
            },
            setup = { rootfs, _ ->
                setupCalls++
                if (hangSetup) {
                    setupStarted.countDown()
                    // Parks inside setup the way a killed process leaves it: the phase
                    // marker already says Setup and the rootfs is already in place, but
                    // the ready marker is not written yet.
                    while (hangSetup) Thread.sleep(5)
                }
                File(rootfs, "etc").mkdirs()
                File(rootfs, "etc/resolv.conf").writeText("nameserver 8.8.8.8\n")
                File(rootfs, "etc/hosts").writeText("127.0.0.1\tlocalhost\n")
            },
            startService = {},
        )
        val env = environment()
        installer.install(env)
        assertTrue(setupStarted.await(10, java.util.concurrent.TimeUnit.SECONDS))
        // What the kill leaves behind: rootfs moved into place, phase marker on Setup,
        // no ready marker — so nothing may read this environment as installed.
        val marker = File(envDir(env.id), ".installing")
        assertEquals("Setup", marker.readText())
        assertTrue(rootfsDir(env.id).isDirectory)
        assertFalse(File(envDir(env.id), ".rootfs-ready").exists())

        // A fresh installer — the restarted process — reads Interrupted and resumes:
        // the rootfs is already there, so only setup runs again.
        val restarted = installer()
        assertEquals(
            RootfsInstall.Interrupted(RootfsInstall.Phase.Setup),
            restarted.stateOf(env.id),
        )
        restarted.install(env)
        val deadline = System.currentTimeMillis() + 10_000
        while (restarted.stateOf(env.id) !is RootfsInstall.Installed &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(10)
        }
        assertEquals(RootfsInstall.Installed, restarted.stateOf(env.id))
        assertEquals(1, fetchCalls)
        assertEquals(1, unpackCalls)
        assertEquals(2, setupCalls)
        assertTrue(File(envDir(env.id), ".rootfs-ready").isFile)

        // Release the parked setup; the cancelled job unwinds without touching the result.
        hangSetup = false
        installer.cancelAndWait(env.id)
    }

    @Test
    fun spaceCheckRunsBeforeUnpacking() = runBlocking {
        val installer = installer()
        // installedSize far beyond any real filesystem: the check must fire before unpack.
        val env = environment(installedSize = Long.MAX_VALUE / 2)
        installer.install(env)
        val deadline = System.currentTimeMillis() + 10_000
        while (installer.stateOf(env.id) !is RootfsInstall.Failed &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(10)
        }
        assertEquals(
            RootfsInstall.Failed(EnvironmentFailure.Install.Space, RootfsInstall.Phase.Unpack),
            installer.stateOf(env.id),
        )
        assertEquals(1, fetchCalls)
        assertEquals(0, unpackCalls)
    }

    @Test
    fun insufficientSpaceDuringDownloadMapsToSpace() = runBlocking {
        val installer = installer()
        val env = environment()
        fetchResult = { _, _ -> DownloadResult.InsufficientSpace(requiredBytes = 1, availableBytes = 0) }
        installer.install(env)
        val deadline = System.currentTimeMillis() + 10_000
        while (installer.stateOf(env.id) !is RootfsInstall.Failed &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(10)
        }
        assertEquals(
            RootfsInstall.Failed(EnvironmentFailure.Install.Space, RootfsInstall.Phase.Download),
            installer.stateOf(env.id),
        )
    }

    @Test
    fun cancelStopsTheInstallAndReturnsToIdle() = runBlocking {
        val installer = installer()
        val env = environment()
        // A fetch that never returns on its own: the install can only end through cancel().
        fetchResult = { _, _ -> awaitCancellation() }
        installer.install(env)
        assertEquals(1, installer.activeJobs.value)
        installer.cancelAndWait(env.id)
        assertEquals(RootfsInstall.Idle, installer.stateOf(env.id))
        // A cancelled install is not a failure: no markers survive it, so a restarted
        // installer also reads Idle — the environment simply still needs install().
        assertFalse(File(envDir(env.id), ".installing").exists())
        assertFalse(File(envDir(env.id), ".install-failed").exists())
        assertEquals(RootfsInstall.Idle, installer().stateOf(env.id))
        assertEquals(0, installer.activeJobs.value)
        // The partial state is kept: a later install() resumes instead of failing outright.
        fetchResult = null
        installer.install(env)
        val deadline = System.currentTimeMillis() + 10_000
        while (installer.stateOf(env.id) !is RootfsInstall.Installed &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(10)
        }
        assertEquals(RootfsInstall.Installed, installer.stateOf(env.id))
    }

    @Test
    fun rootfsDirWithoutReadyMarkerOnlyRerunsSetup() = runBlocking {
        val installer = installer()
        val env = environment()
        // A rootfs moved into place but never set up — killed mid-setup or predating the
        // marker — must not count as installed: setup runs again, the marker lands, and
        // nothing is re-downloaded or re-unpacked.
        val rootfs = rootfsDir(env.id)
        File(rootfs, "bin").mkdirs()
        File(rootfs, "bin/sh").writeText("#!/bin/sh\n")
        installer.install(env)
        val deadline = System.currentTimeMillis() + 10_000
        while (installer.stateOf(env.id) !is RootfsInstall.Installed &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(10)
        }
        assertEquals(RootfsInstall.Installed, installer.stateOf(env.id))
        assertEquals(0, fetchCalls)
        assertEquals(0, unpackCalls)
        assertEquals(1, setupCalls)
        assertTrue(File(envDir(env.id), ".rootfs-ready").isFile)
        assertTrue(File(rootfs, "etc/resolv.conf").isFile)
    }

    @Test
    fun ep1LeftoversNeverReadAsInstalled() {
        val env = environment()
        // What ep.1 could leave: a rootfs directory with no markers at all — the ready
        // marker write was swallowed, or the install predates the markers. A fresh
        // installer must not call that installed; the card offers continue-install.
        val rootfs = rootfsDir(env.id)
        rootfs.mkdirs()
        val unmarked = installer()
        assertEquals(RootfsInstall.Idle, unmarked.stateOf(env.id))
        assertFalse(unmarked.installed(env))

        // Or ep.1 wrote `.rootfs-ready` while setup never completed (missing resolv.conf/hosts
        // or dangling symlink left behind): still incomplete, and nothing is auto-deleted.
        File(envDir(env.id), ".rootfs-ready").writeText("")
        File(rootfs, "etc").mkdirs()
        java.nio.file.Files.createSymbolicLink(
            File(rootfs, "etc/resolv.conf").toPath(),
            java.nio.file.Paths.get("/run/systemd/resolve/stub-resolv.conf"),
        )
        val halfConfigured = installer()
        assertEquals(RootfsInstall.Idle, halfConfigured.stateOf(env.id))
        assertFalse(halfConfigured.installed(env))
        assertTrue(rootfs.isDirectory)

        // Once setup's real files are present alongside the marker, it reads Installed.
        File(rootfs, "etc/resolv.conf").delete()
        File(rootfs, "etc/resolv.conf").writeText("nameserver 8.8.8.8\n")
        File(rootfs, "etc/hosts").writeText("127.0.0.1\tlocalhost\n")
        val finished = installer()
        assertEquals(RootfsInstall.Installed, finished.stateOf(env.id))
        assertTrue(finished.installed(env))
    }

    @Test
    fun deletingLeftoverDoesNotResumeAsUnpackedRootfs() = runBlocking {
        // EI-1: a failed/killed delete drops `.rootfs-ready` and renames `rootfs` to
        // `rootfs.deleting`. A fresh installer must treat it as incomplete and re-install
        // from scratch (cleaning up `rootfs.deleting`), never skipping unpack.
        val env = environment()
        val deleting = File(envDir(env.id), DELETING_ROOTFS_NAME)
        File(deleting, "bin").mkdirs()
        File(deleting, "bin/sh").writeText("partial")
        val installer = installer()
        assertFalse(installer.installed(env))
        assertEquals(RootfsInstall.Idle, installer.stateOf(env.id))

        installer.install(env)
        val deadline = System.currentTimeMillis() + 10_000
        while (installer.stateOf(env.id) !is RootfsInstall.Installed &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(10)
        }
        assertEquals(RootfsInstall.Installed, installer.stateOf(env.id))
        assertEquals(1, fetchCalls)
        assertEquals(1, unpackCalls)
        assertEquals(1, setupCalls)
        assertFalse(deleting.exists())
    }

    @Test
    fun offlinePastTheLimitCancelsTheDownload() = runBlocking {
        val installer = installer(offlinePauseLimitMs = 200)
        val env = environment()
        fetchResult = { _, _ -> awaitCancellation() }
        installer.install(env)
        // Let the job reach the download phase, then cut the network: past the limit the
        // install must stop on its own instead of holding the foreground service forever.
        val installingDeadline = System.currentTimeMillis() + 10_000
        while (installer.stateOf(env.id) !is RootfsInstall.Installing &&
            System.currentTimeMillis() < installingDeadline
        ) {
            Thread.sleep(10)
        }
        network.value = NetworkState(available = false, networkId = "none")
        // stateOf reads Idle as soon as cancel() lands; the job's own finally still
        // needs a moment to drop the active count, so both are awaited together.
        val idleDeadline = System.currentTimeMillis() + 10_000
        while ((installer.stateOf(env.id) !is RootfsInstall.Idle ||
                installer.activeJobs.value != 0) &&
            System.currentTimeMillis() < idleDeadline
        ) {
            Thread.sleep(10)
        }
        assertEquals(RootfsInstall.Idle, installer.stateOf(env.id))
        assertEquals(0, installer.activeJobs.value)
    }

    @Test
    fun stalledDownloadIsCancelledWhileNetworkStaysUp() = runBlocking {
        val installer = installer(stalledDownloadLimitMs = 200)
        val env = environment()
        // The network reports available the whole time; the download simply never
        // delivers another byte — the half-connected Wi-Fi the offline watcher
        // cannot see. Past the stall limit the install must stop on its own.
        fetchResult = { _, onProgress ->
            onProgress(100, 1000)
            awaitCancellation()
        }
        installer.install(env)
        // stateOf reads Idle as soon as cancel() lands; the job's own finally still
        // needs a moment to drop the active count, so both are awaited together.
        val idleDeadline = System.currentTimeMillis() + 10_000
        while ((installer.stateOf(env.id) !is RootfsInstall.Idle ||
                installer.activeJobs.value != 0) &&
            System.currentTimeMillis() < idleDeadline
        ) {
            Thread.sleep(10)
        }
        assertEquals(RootfsInstall.Idle, installer.stateOf(env.id))
        assertEquals(0, installer.activeJobs.value)
    }

    @Test
    fun progressingDownloadIsNotCancelled() = runBlocking {
        val installer = installer(stalledDownloadLimitMs = 200)
        val env = environment()
        // Bytes keep arriving inside every stall window, so the guard stays disarmed
        // even though the whole download outlasts the limit.
        fetchResult = { target, onProgress ->
            repeat(10) {
                onProgress((it + 1) * 100L, 1000)
                Thread.sleep(50)
            }
            target.parentFile?.mkdirs()
            target.writeText("archive-bytes")
            DownloadResult.Success(target, singleConnectionFallback = false)
        }
        installer.install(env)
        val deadline = System.currentTimeMillis() + 10_000
        while (installer.stateOf(env.id) !is RootfsInstall.Installed &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(10)
        }
        assertEquals(RootfsInstall.Installed, installer.stateOf(env.id))
        assertEquals(1, unpackCalls)
    }

    @Test
    fun rootfsRequestPinsAbsoluteUrlsAndSharesSiteRelativeOnes() {
        val sites = listOf(DownloadSite("https://a.example"), DownloadSite("https://b.example"))
        val (absoluteSites, absolutePath) = rootfsRequest("https://files.example/rootfs.tar.xz", sites)!!
        assertEquals(1, absoluteSites.size)
        assertEquals("rootfs.tar.xz", absolutePath)
        val (relativeSites, relativePath) = rootfsRequest("images/rootfs.tar.xz", sites)!!
        assertEquals(sites, relativeSites)
        assertEquals("images/rootfs.tar.xz", relativePath)
        // The scheme is case-insensitive, so an uppercase HTTPS still pins its own site
        // instead of being mistaken for a site-relative path.
        val (upperSites, upperPath) = rootfsRequest("HTTPS://Files.Example/rootfs.tar.xz", sites)!!
        assertEquals(listOf(DownloadSite("HTTPS://Files.Example")), upperSites)
        assertEquals("rootfs.tar.xz", upperPath)
        // Host-absolute paths, bare hosts and blank urls are not fetchable.
        assertTrue(rootfsRequest("", sites) == null)
        assertTrue(rootfsRequest("/abs", sites) == null)
        assertTrue(rootfsRequest("https://files.example", sites) == null)
        assertTrue(rootfsRequest("https://files.example/", sites) == null)
    }

    @Test
    fun `concurrent installs of one environment fetch once`() {
        // startService parks both callers before the job is registered; without an atomic
        // check-and-set both would launch a job and fetch the archive twice.
        val gate = java.util.concurrent.CountDownLatch(1)
        val fetches = java.util.concurrent.atomic.AtomicInteger()
        val installer = RootfsInstaller(
            filesDir = filesDir,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            networkState = network,
            fetch = { _, target, _ ->
                fetches.incrementAndGet()
                Thread.sleep(150)
                target.parentFile?.mkdirs()
                target.writeText("archive")
                DownloadResult.Success(target, singleConnectionFallback = false)
            },
            unpack = { _, staging, _, _, _, _ ->
                staging.mkdirs()
                File(staging, "bin").mkdirs()
                File(staging, "bin/sh").writeText("#!/bin/sh\n")
                RootfsUnpack.Result.Success(files = 1)
            },
            setup = { _, _ -> },
            startService = { gate.await() },
            dispatcher = Dispatchers.Default,
        )
        val env = environment()
        val first = Thread { installer.install(env) }
        val second = Thread { installer.install(env) }
        first.start()
        second.start()
        Thread.sleep(300)
        gate.countDown()
        first.join(10_000)
        second.join(10_000)
        val deadline = System.currentTimeMillis() + 10_000
        while (installer.stateOf(env.id) !is RootfsInstall.Installed &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(10)
        }
        assertEquals(RootfsInstall.Installed, installer.stateOf(env.id))
        assertEquals(1, fetches.get())
    }

    @Test
    fun `a failed unpack removes the staging directory`() = runBlocking {
        val installer = RootfsInstaller(
            filesDir = filesDir,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            networkState = network,
            fetch = { _, target, _ ->
                target.parentFile?.mkdirs()
                target.writeText("archive")
                DownloadResult.Success(target, singleConnectionFallback = false)
            },
            unpack = { _, staging, _, _, _, _ ->
                staging.mkdirs()
                File(staging, "partial").writeText("half-written")
                RootfsUnpack.Result.Failure(UnpackFailure.Unsafe)
            },
            setup = { _, _ -> },
            startService = {},
        )
        val env = environment()
        installer.install(env)
        val deadline = System.currentTimeMillis() + 10_000
        while (installer.stateOf(env.id) !is RootfsInstall.Failed &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(10)
        }
        assertTrue(installer.stateOf(env.id) is RootfsInstall.Failed)
        assertFalse(File(filesDir, "environments/42/rootfs.tmp").exists())
    }

    @Test
    fun localArchiveIsStagedAndPickedCopyDeleted() = runBlocking {
        val installer = installer()
        val picked = pickedArchive()
        val env = localEnvironment(archive = picked)
        installer.install(env)
        val deadline = System.currentTimeMillis() + 10_000
        while (installer.stateOf(env.id) !is RootfsInstall.Installed &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(10)
        }
        assertEquals(RootfsInstall.Installed, installer.stateOf(env.id))
        assertTrue(rootfsDir(env.id).isDirectory)
        // Staging consumed the copy: the picked file moved into the download slot,
        // so the picked path itself is gone once the install is done.
        assertFalse(picked.exists())
        assertEquals(0, fetchCalls)
        assertEquals(1, unpackCalls)
    }

    @Test
    fun soleClaimantLocalArchiveMovesIntoTheDownloadSlot() = runBlocking {
        // Unpack parks forever so the staged archive can be inspected mid-install.
        val installer = RootfsInstaller(
            filesDir = filesDir,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            networkState = network,
            fetch = { _, _, _ -> DownloadResult.IoError("local imports never fetch") },
            unpack = { _, _, _, _, _, _ -> awaitCancellation() },
            setup = { _, _ -> },
            startService = {},
        )
        val picked = pickedArchive(content = "x".repeat(8192))
        val pickedKey =
            Files.readAttributes(picked.toPath(), BasicFileAttributes::class.java).fileKey()
        val pickedSize = picked.length()
        val env = localEnvironment(archive = picked)
        installer.install(env)
        val archive = File(envDir(env.id), "download/rootfs")
        val stagedDeadline = System.currentTimeMillis() + 10_000
        while (!archive.isFile && System.currentTimeMillis() < stagedDeadline) {
            Thread.sleep(10)
        }
        assertTrue(archive.isFile)
        assertEquals(pickedSize, archive.length())
        assertFalse("the only claimant's copy moved; the picked path is gone", picked.exists())
        // The slot file is the picked file itself — moved, not copied then deleted.
        assertEquals(
            pickedKey,
            Files.readAttributes(archive.toPath(), BasicFileAttributes::class.java).fileKey(),
        )
        installer.cancelAndWait(env.id)
    }

    @Test
    fun sharedLocalArchiveIsCopiedIntoTheDownloadSlot() = runBlocking {
        val unpackStarted = java.util.concurrent.CountDownLatch(1)
        val installer = RootfsInstaller(
            filesDir = filesDir,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            networkState = network,
            fetch = { _, _, _ -> DownloadResult.IoError("local imports never fetch") },
            unpack = { _, _, _, _, _, _ ->
                unpackStarted.countDown()
                awaitCancellation()
            },
            setup = { _, _ -> },
            startService = {},
        )
        val picked = pickedArchive(content = "y".repeat(8192))
        val pickedSize = picked.length()
        // A Termux restore of the same backup still reads the picked path, so the
        // distro install copies the archive into the slot and leaves it in place.
        PickedBackups.claimTermux(9, picked)
        val env = localEnvironment(archive = picked)
        installer.install(env)
        // isFile fires while copyTo is still streaming; unpack entry means the staged
        // copy is complete and the install is parked mid-run.
        assertTrue(unpackStarted.await(10, java.util.concurrent.TimeUnit.SECONDS))
        val archive = File(envDir(env.id), "download/rootfs")
        assertTrue(archive.isFile)
        assertEquals(pickedSize, archive.length())
        assertTrue("the Termux claim still reads the picked path", picked.isFile)
        // A second file, not another name for the picked one: the other claimant
        // keeps reading the original while the slot unpacks its own copy.
        assertFalse(Files.isSameFile(picked.toPath(), archive.toPath()))
        installer.cancelAndWait(env.id)
        PickedBackups.releaseTermux(filesDir, 9)
        assertFalse(picked.exists())
    }

    @Test
    fun missingLocalArchiveFailsAsFilesNotDownload() = runBlocking {
        val installer = installer()
        // What a purged or lost copy looks like to the installer: the file:// source names
        // a path that is not there. That is a file problem, not a download one.
        val missing = File(PickedBackups.dir(filesDir), "picked-gone.tar")
        val env = localEnvironment(archive = missing)
        installer.install(env)
        val deadline = System.currentTimeMillis() + 10_000
        while (installer.stateOf(env.id) !is RootfsInstall.Failed &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(10)
        }
        assertEquals(
            RootfsInstall.Failed(EnvironmentFailure.Install.Files, RootfsInstall.Phase.Download),
            installer.stateOf(env.id),
        )
        assertEquals(0, fetchCalls)
        assertEquals(0, unpackCalls)
    }

    @Test
    fun sizeMismatchedLocalArchiveFailsAsFiles() = runBlocking {
        val installer = installer()
        val picked = pickedArchive()
        val env = localEnvironment(archive = picked, size = picked.length() + 1)
        installer.install(env)
        val deadline = System.currentTimeMillis() + 10_000
        while (installer.stateOf(env.id) !is RootfsInstall.Failed &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(10)
        }
        assertEquals(
            RootfsInstall.Failed(EnvironmentFailure.Install.Files, RootfsInstall.Phase.Download),
            installer.stateOf(env.id),
        )
    }

    @Test
    fun cancelledLocalInstallKeepsStagedArchiveForResume() = runBlocking {
        var hangUnpack = true
        var unpacks = 0
        val unpackStarted = java.util.concurrent.CountDownLatch(1)
        val installer = RootfsInstaller(
            filesDir = filesDir,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            networkState = network,
            fetch = { _, _, _ -> DownloadResult.IoError("local imports never fetch") },
            unpack = { _, staging, _, _, _, _ ->
                unpacks++
                unpackStarted.countDown()
                if (hangUnpack) awaitCancellation()
                staging.mkdirs()
                File(staging, "bin").mkdirs()
                RootfsUnpack.Result.Success(files = 1)
            },
            setup = { rootfs, _ -> File(rootfs, "etc").mkdirs() },
            startService = {},
        )
        val picked = pickedArchive()
        val env = localEnvironment(archive = picked)
        installer.install(env)
        // Staging precedes unpacking: once the archive sits in the download slot the picked
        // copy is already released, even though the install is still running. The cancel
        // has to land while the unpack is parked — in the gap between staging and the
        // unpack call it would never run, and the resume would only unpack once.
        assertTrue(unpackStarted.await(10, java.util.concurrent.TimeUnit.SECONDS))
        val archive = File(envDir(env.id), "download/rootfs")
        assertTrue(archive.isFile)
        assertFalse(picked.exists())
        installer.cancelAndWait(env.id)
        assertEquals(RootfsInstall.Idle, installer.stateOf(env.id))
        // The staged archive survives the cancel, so the resume never needs the copy.
        assertTrue(archive.isFile)
        hangUnpack = false
        installer.install(env)
        val deadline = System.currentTimeMillis() + 10_000
        while (installer.stateOf(env.id) !is RootfsInstall.Installed &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(10)
        }
        assertEquals(RootfsInstall.Installed, installer.stateOf(env.id))
        // The killed unpack ran once and the resume ran it again; the archive was kept.
        assertEquals(2, unpacks)
        installer.cancelAndWait(env.id)
    }

    @Test
    fun `a job cancelled before its first dispatch leaves no picked-copy claim`() = runBlocking {
        // The dispatcher parks the install block until runAll: cancelling while it is
        // still queued is the pre-dispatch cancel that must not leak the picked-copy
        // claim — installSteps never ran, so nothing would ever release it.
        val dispatcher = QueuedDispatcher()
        val installer = RootfsInstaller(
            filesDir = filesDir,
            scope = CoroutineScope(SupervisorJob() + dispatcher),
            networkState = network,
            fetch = { _, _, _ -> DownloadResult.IoError("local imports never fetch") },
            unpack = { _, staging, _, _, _, _ ->
                staging.mkdirs()
                RootfsUnpack.Result.Success(files = 1)
            },
            setup = { _, _ -> },
            startService = {},
            dispatcher = dispatcher,
        )
        val picked = pickedArchive()
        val env = localEnvironment(archive = picked)
        try {
            installer.install(env)
            // A queued coroutine only completes its cancellation when the dispatcher runs
            // its block, so the drain — not cancelAndWait's join — is what ends the job.
            installer.cancel(env.id)
            dispatcher.runAll()
            installer.cancelAndWait(env.id)
            assertFalse(
                "a job that never ran must not keep the picked copy claimed",
                PickedBackups.distroIsSoleClaimant(env.id, picked),
            )
            assertTrue(picked.isFile)
            // The environment still installs: the retry claims the copy inside its
            // job and stages it into the download slot like any local import.
            installer.install(env)
            dispatcher.runAll()
            val deadline = System.currentTimeMillis() + 10_000
            while (installer.stateOf(env.id) !is RootfsInstall.Installed &&
                System.currentTimeMillis() < deadline
            ) {
                Thread.sleep(10)
            }
            assertEquals(RootfsInstall.Installed, installer.stateOf(env.id))
            assertFalse(picked.exists())
        } finally {
            PickedBackups.releaseDistro(filesDir, env.id)
        }
    }

    @Test
    fun resetOnAQueuedInstallLeavesTheCopyForTheRecord() = runBlocking {
        // install() parks before the job's first dispatch; until then the picked copy
        // is protected by the environment record, not a claim — reset() has nothing
        // to release, and the record keeps the copy for the install that never ran.
        val dispatcher = QueuedDispatcher()
        val installer = RootfsInstaller(
            filesDir = filesDir,
            scope = CoroutineScope(SupervisorJob() + dispatcher),
            networkState = network,
            fetch = { _, _, _ -> DownloadResult.IoError("unused") },
            unpack = { _, staging, _, _, _, _ ->
                staging.mkdirs()
                RootfsUnpack.Result.Success(files = 1)
            },
            setup = { _, _ -> },
            startService = {},
            dispatcher = dispatcher,
        )
        val picked = pickedArchive()
        val env = localEnvironment(archive = picked)
        try {
            installer.install(env)
            PickedBackups.sweep(filesDir, listOf(env))
            assertTrue(picked.isFile)
            installer.reset(env.id)
            PickedBackups.sweep(filesDir, listOf(env))
            assertTrue("the record still needs the copy", picked.isFile)
            // A later install claims the copy inside its job and stages it as usual.
            installer.install(env)
            dispatcher.runAll()
            val deadline = System.currentTimeMillis() + 10_000
            while (installer.stateOf(env.id) !is RootfsInstall.Installed &&
                System.currentTimeMillis() < deadline
            ) {
                Thread.sleep(10)
            }
            assertEquals(RootfsInstall.Installed, installer.stateOf(env.id))
            assertFalse(picked.exists())
        } finally {
            PickedBackups.releaseDistro(filesDir, env.id)
        }
    }

    @Test
    fun `an unpack exception removes the staging directory`() = runBlocking {
        val installer = RootfsInstaller(
            filesDir = filesDir,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            networkState = network,
            fetch = { _, target, _ ->
                target.parentFile?.mkdirs()
                target.writeText("archive")
                DownloadResult.Success(target, singleConnectionFallback = false)
            },
            unpack = { _, staging, _, _, _, _ ->
                staging.mkdirs()
                File(staging, "partial").writeText("half-written")
                throw IllegalStateException("corrupt header")
            },
            setup = { _, _ -> },
            startService = {},
        )
        val env = environment()
        installer.install(env)
        val deadline = System.currentTimeMillis() + 10_000
        while (installer.stateOf(env.id) !is RootfsInstall.Failed &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(10)
        }
        assertTrue(installer.stateOf(env.id) is RootfsInstall.Failed)
        assertFalse(File(filesDir, "environments/42/rootfs.tmp").exists())
    }
}

/**
 * A dispatcher that parks every block until the test drains it, so a test decides
 * exactly when a launched coroutine gets its first dispatch — the window a
 * pre-dispatch cancel lives in.
 */
private class QueuedDispatcher : CoroutineDispatcher() {
    private val queue = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        queue += block
    }

    /** Runs every block queued so far; a block re-queues itself at each suspension. */
    fun runAll() {
        while (true) {
            val next = queue.poll() ?: return
            next.run()
        }
    }
}
