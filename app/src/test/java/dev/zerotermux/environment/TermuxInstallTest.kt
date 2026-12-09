package dev.zerotermux.environment

import dev.zerotermux.download.DownloadResult
import dev.zerotermux.download.NetworkState
import dev.zerotermux.download.TestHttpServer
import dev.zerotermux.environment.data.TermuxInstaller
import dev.zerotermux.environment.data.bootstrapRequest
import dev.zerotermux.environment.data.fetchBootstrapArchive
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
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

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

    private fun release(url: String, sha256: String = "0".repeat(64)) = TermuxBootstrap.parseRelease(
        """{"version":"test-1","files":{"aarch64":{"url":"$url","sha256":"$sha256"}}}""",
    )!!

    private class Fixture(
        val installer: TermuxInstaller,
        val fetchCalls: MutableList<TermuxBootstrap.Archive>,
        val secondStageCalls: MutableList<Unit>,
        val network: MutableStateFlow<NetworkState>,
    )

    private fun fixture(
        rel: TermuxBootstrap.Release?,
        abi: String? = "aarch64",
        fetch: (suspend (TermuxBootstrap.Archive, File, (Long, Long) -> Unit) -> DownloadResult)? = null,
        secondStageResult: Boolean = true,
        network: MutableStateFlow<NetworkState> = MutableStateFlow(NetworkState(true, "test")),
    ): Fixture {
        val fetchCalls = mutableListOf<TermuxBootstrap.Archive>()
        val secondStageCalls = mutableListOf<Unit>()
        val zip = bootstrapZip()
        val realFetch = fetch ?: { archive, target, onProgress ->
            fetchCalls += archive
            onProgress(1, 2)
            target.parentFile?.mkdirs()
            zip.copyTo(target, overwrite = true)
            DownloadResult.Success(target, singleConnectionFallback = false)
        }
        val installer = TermuxInstaller(
            filesDir = filesDir,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            release = { rel },
            abi = abi,
            networkState = network,
            fetch = realFetch,
            secondStage = {
                secondStageCalls += Unit
                secondStageResult
            },
            dispatcher = Dispatchers.Unconfined,
        )
        return Fixture(installer, fetchCalls, secondStageCalls, network)
    }

    @Test
    fun installDownloadsVerifiesExtractsAndMarksSecondStage() {
        assumePosix()
        val fixture = fixture(release("https://example.com/bootstrap-aarch64.zip"))
        fixture.installer.install()

        assertEquals(TermuxInstaller.State.Installed, fixture.installer.state.value)
        assertTrue(File(filesDir, "usr/bin/real-tool").isFile)
        assertTrue(java.nio.file.Files.isSymbolicLink(File(filesDir, "usr/bin/tool").toPath()))
        assertEquals(1, fixture.secondStageCalls.size)
        assertEquals("test-1", File(filesDir, "termux/second-stage.done").readText())
        assertFalse(File(filesDir, "termux/bootstrap-aarch64.zip").exists())
    }

    @Test
    fun installSkipsDownloadWhenPrefixAlreadyExists() {
        assumePosix()
        // First install completes; a second install() must not fetch again.
        val fixture = fixture(release("https://example.com/bootstrap-aarch64.zip"))
        fixture.installer.install()
        fixture.installer.install()
        assertEquals(TermuxInstaller.State.Installed, fixture.installer.state.value)
        assertEquals(1, fixture.fetchCalls.size)
        assertEquals(1, fixture.secondStageCalls.size)
    }

    @Test
    fun offlineFailsBeforeFetching() {
        val fixture = fixture(
            release("https://example.com/bootstrap-aarch64.zip"),
            network = MutableStateFlow(NetworkState(false, "")),
        )
        fixture.installer.install()
        val state = fixture.installer.state.value
        assertTrue(state is TermuxInstaller.State.Failed)
        assertEquals(EnvironmentFailure.Install.NoNetwork, (state as TermuxInstaller.State.Failed).reason)
        assertTrue(fixture.fetchCalls.isEmpty())
    }

    @Test
    fun missingReleaseOrAbiFails() {
        val noRelease = fixture(null)
        noRelease.installer.install()
        assertTrue(noRelease.installer.state.value is TermuxInstaller.State.Failed)

        val noAbi = fixture(release("https://example.com/x.zip"), abi = "arm")
        noAbi.installer.install()
        assertTrue(noAbi.installer.state.value is TermuxInstaller.State.Failed)
    }

    @Test
    fun downloadFailuresMapToInstallReasons() {
        fun failing(result: DownloadResult) = fixture(
            release("https://example.com/bootstrap-aarch64.zip"),
            fetch = { _, _, _ -> result },
        )
        val cases = listOf(
            DownloadResult.ChecksumMismatch("a", "b") to EnvironmentFailure.Install.Verify,
            DownloadResult.InsufficientSpace(1, 0) to EnvironmentFailure.Install.Space,
            DownloadResult.IoError("boom") to EnvironmentFailure.Install.Download,
            DownloadResult.NoProgress(0, "stuck") to EnvironmentFailure.Install.Download,
        )
        for ((result, reason) in cases) {
            val f = failing(result)
            f.installer.install()
            val state = f.installer.state.value
            assertTrue("$result", state is TermuxInstaller.State.Failed)
            assertEquals(reason, (state as TermuxInstaller.State.Failed).reason)
        }
    }

    @Test
    fun secondStageFailureKeepsPrefixAndRetriesOnlySecondStage() {
        assumePosix()
        var stageResult = false
        val zip = bootstrapZip()
        val installer = TermuxInstaller(
            filesDir = filesDir,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            release = { release("https://example.com/bootstrap-aarch64.zip") },
            abi = "aarch64",
            networkState = MutableStateFlow(NetworkState(true, "t")),
            fetch = { _, target, _ ->
                target.parentFile?.mkdirs()
                zip.copyTo(target, overwrite = true)
                DownloadResult.Success(target, false)
            },
            secondStage = { stageResult },
            dispatcher = Dispatchers.Unconfined,
        )
        installer.install()
        assertTrue(installer.state.value is TermuxInstaller.State.Failed)
        assertTrue(File(filesDir, "usr/bin/real-tool").isFile) // prefix stays
        stageResult = true
        installer.install()
        assertEquals(TermuxInstaller.State.Installed, installer.state.value)
    }

    @Test
    fun homeAndTcacheExistBeforeThePrefixCanLaunch() {
        assumePosix()
        // An install killed between the prefix rename and the directory creation must not
        // leave a prefix whose binds point at missing directories: install() recreates them.
        File(filesDir, "usr").mkdirs()
        File(filesDir, "termux").mkdirs()
        File(filesDir, "termux/second-stage.done").writeText("test-1")
        val fixture = fixture(release("https://example.com/bootstrap-aarch64.zip"))
        fixture.installer.install()
        assertEquals(TermuxInstaller.State.Installed, fixture.installer.state.value)
        assertTrue(File(filesDir, "home").isDirectory)
        assertTrue(File(filesDir, "tcache").isDirectory)
        assertTrue(fixture.fetchCalls.isEmpty())
    }

    @Test
    fun installKilledMidwayReadsAsInterruptedAndResumes() {
        assumePosix()
        // A fetch that never returns stands in for the process being killed mid-install:
        // the job stays parked here, but a new installer has no memory of it.
        val killed = fixture(
            release("https://example.com/bootstrap-aarch64.zip"),
            fetch = { _, _, _ -> awaitCancellation() },
        )
        killed.installer.install()
        assertTrue(File(filesDir, "termux/.installing").isFile)

        // No .install-failed was written, so the restart reads the run as interrupted
        // and install() — the path resumeInstalls uses — finishes what is missing.
        val restarted = fixture(release("https://example.com/bootstrap-aarch64.zip"))
        assertEquals(
            TermuxInstaller.State.Interrupted(TermuxInstaller.Phase.Download),
            restarted.installer.state.value,
        )
        restarted.installer.install()
        assertEquals(TermuxInstaller.State.Installed, restarted.installer.state.value)
        assertEquals(1, restarted.fetchCalls.size)
        assertEquals(1, restarted.secondStageCalls.size)
    }

    @Test
    fun cancelStopsTheInstallAndReturnsToIdle() {
        val fetchStarted = CountDownLatch(1)
        val fixture = fixture(
            release("https://example.com/bootstrap-aarch64.zip"),
            fetch = { _, _, _ ->
                fetchStarted.countDown()
                awaitCancellation()
            },
        )
        fixture.installer.install()
        assertTrue(fetchStarted.await(5, TimeUnit.SECONDS))
        runBlocking { fixture.installer.cancelAndWait() }
        assertEquals(TermuxInstaller.State.Idle, fixture.installer.state.value)
        assertEquals(0, fixture.installer.activeJobs.value)
    }

    @Test
    fun bootstrapRequestSplitsSiteAndPath() {
        val (site, path) = bootstrapRequest(
            "https://github.com/termux/termux-packages/releases/download/bootstrap-1/bootstrap-aarch64.zip",
        )!!
        assertEquals("https://github.com", site.rootUrl)
        assertEquals("termux/termux-packages/releases/download/bootstrap-1/bootstrap-aarch64.zip", path)
        // Site-relative paths and bare hosts are not absolute archive urls.
        assertEquals(null, bootstrapRequest("not-a-url"))
        assertEquals(null, bootstrapRequest("relative/bootstrap.zip"))
        assertEquals(null, bootstrapRequest("https://example.com"))
        assertEquals(null, bootstrapRequest("https://example.com/"))
        // The scheme match is case-insensitive, like everywhere else.
        val (upperSite, upperPath) = bootstrapRequest("HTTPS://Example.com/bootstrap.zip")!!
        assertEquals("HTTPS://Example.com", upperSite.rootUrl)
        assertEquals("bootstrap.zip", upperPath)
    }

    @Test
    fun fetchBootstrapArchiveDownloadsVerifiedFile() {
        val zip = bootstrapZip()
        val server = TestHttpServer(zip.readBytes()).start()
        try {
            val sha = TermuxBootstrap.sha256Hex(zip)
            val archive = TermuxBootstrap.Archive(
                abi = "aarch64",
                url = "${server.site.rootUrl}bootstrap-aarch64.zip",
                sha256 = sha,
            )
            val target = File(filesDir, "termux/bootstrap-aarch64.zip")
            val result = runBlocking {
                fetchBootstrapArchive(
                    archive, target,
                    networkState = MutableStateFlow(NetworkState(true, "t")),
                    allowInsecureHttp = true,
                ) { _, _ -> }
            }
            assertTrue(result is DownloadResult.Success)
            assertEquals(zip.readBytes().toList(), target.readBytes().toList())
        } finally {
            server.stop()
        }
    }

    @Test
    fun fetchBootstrapArchiveRejectsInsecureHttp() {
        val zip = bootstrapZip()
        val server = TestHttpServer(zip.readBytes()).start()
        try {
            val archive = TermuxBootstrap.Archive(
                abi = "aarch64",
                url = "${server.site.rootUrl}bootstrap-aarch64.zip",
                sha256 = "0".repeat(64),
            )
            val result = runBlocking {
                fetchBootstrapArchive(archive, File(filesDir, "x.zip"), null, allowInsecureHttp = false) { _, _ -> }
            }
            assertTrue(result is DownloadResult.IoError)
        } finally {
            server.stop()
        }
    }
}
