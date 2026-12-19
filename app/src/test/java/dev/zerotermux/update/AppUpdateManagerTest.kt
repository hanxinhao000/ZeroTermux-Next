package dev.zerotermux.update

import dev.zerotermux.catalog.AppRelease
import dev.zerotermux.catalog.Catalog
import dev.zerotermux.catalog.CatalogState
import dev.zerotermux.common.RepairSession
import dev.zerotermux.download.DownloadRequest
import dev.zerotermux.download.DownloadResult
import dev.zerotermux.download.DownloadSite
import dev.zerotermux.update.data.AppUpdateManager
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppUpdateManagerTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val sites = listOf(DownloadSite("https://example.com"))

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun release(
        versionCode: Long,
        payload: ByteArray = "apk-content-$versionCode".toByteArray(),
        sha256: String = sha256Hex(payload),
        sizeBytes: Long = payload.size.toLong(),
    ) = AppRelease(
        versionName = "1.0.$versionCode",
        versionCode = versionCode,
        url = "app/zerotermux-$versionCode.apk",
        sizeBytes = sizeBytes,
        sha256 = sha256,
        publishedAt = 1700000000L,
    )

    private fun readyCatalog(app: AppRelease?) = CatalogState.Ready(
        catalog = Catalog(
            schema = 1,
            generatedAt = 1700000000L,
            items = emptyList(),
            skipped = emptyList(),
            app = app,
        ),
        cachedAt = null,
    )

    @Test
    fun versionComparisonRequiresStrictlyGreaterVersionCode() = runBlocking {
        val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val catalogState = MutableStateFlow<CatalogState>(CatalogState.Loading)
        val cacheDir = temporaryFolder.newFolder("update-compare")
        val manager = AppUpdateManager(
            updateCacheDir = cacheDir,
            scope = managerScope,
            catalogState = catalogState,
            sites = sites,
            currentVersionCode = 10L,
            dispatcher = Dispatchers.Unconfined,
            fetch = { _, _, target, _ -> DownloadResult.Success(target, false) },
            canInstallPackages = { true },
            openInstallSettings = {},
            launchPackageInstaller = { true },
        )

        assertEquals(AppUpdate.None, manager.state.value)

        catalogState.value = readyCatalog(release(versionCode = 9L))
        assertEquals(AppUpdate.None, manager.state.value)

        catalogState.value = readyCatalog(release(versionCode = 10L))
        assertEquals(AppUpdate.None, manager.state.value)

        val newer = release(versionCode = 11L)
        catalogState.value = readyCatalog(newer)
        assertEquals(AppUpdate.Available(newer), manager.state.value)

        // Catalog refresh removing the update clears Available back to None.
        catalogState.value = readyCatalog(null)
        assertEquals(AppUpdate.None, manager.state.value)
        managerScope.cancel()
    }

    @Test
    fun repairModeSkipsTheAutomaticCheckUntilItEnds() = runBlocking {
        val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val newer = release(versionCode = 11L)
        val catalogState = MutableStateFlow<CatalogState>(readyCatalog(newer))
        val repairMode = MutableStateFlow<RepairSession?>(RepairSession.Manual)
        val manager = AppUpdateManager(
            updateCacheDir = temporaryFolder.newFolder("update-repair"),
            scope = managerScope,
            catalogState = catalogState,
            sites = sites,
            currentVersionCode = 10L,
            dispatcher = Dispatchers.Unconfined,
            fetch = { _, _, target, _ -> DownloadResult.Success(target, false) },
            canInstallPackages = { true },
            openInstallSettings = {},
            launchPackageInstaller = { true },
            repairMode = repairMode,
        )

        // Neither the catalog at hand nor a refresh during the session is evaluated.
        assertEquals(AppUpdate.None, manager.state.value)
        catalogState.value = readyCatalog(release(versionCode = 12L))
        assertEquals(AppUpdate.None, manager.state.value)

        // Leaving repair mode evaluates the catalog as it stands then.
        repairMode.value = null
        assertEquals(AppUpdate.Available(release(versionCode = 12L)), manager.state.value)
        managerScope.cancel()
    }

    @Test
    fun unconfiguredSitesAlwaysStayNone() = runBlocking {
        val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val catalogState = MutableStateFlow<CatalogState>(readyCatalog(release(versionCode = 99L)))
        val cacheDir = temporaryFolder.newFolder("update-unconfigured")
        val manager = AppUpdateManager(
            updateCacheDir = cacheDir,
            scope = managerScope,
            catalogState = catalogState,
            sites = emptyList(),
            currentVersionCode = 10L,
            dispatcher = Dispatchers.Unconfined,
            fetch = { _, _, target, _ -> DownloadResult.Success(target, false) },
            canInstallPackages = { true },
            openInstallSettings = {},
            launchPackageInstaller = { true },
        )

        assertEquals(AppUpdate.None, manager.state.value)
        manager.download()
        assertEquals(AppUpdate.None, manager.state.value)
        managerScope.cancel()
    }

    @Test
    fun downloadVerificationFailureDeletesFileAndReportsFailed() = runBlocking {
        val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val validBytes = "expected-apk-bytes".toByteArray()
        val update = release(versionCode = 12L, payload = validBytes)
        val catalogState = MutableStateFlow<CatalogState>(readyCatalog(update))
        val cacheDir = temporaryFolder.newFolder("update-verify-fail")

        val manager = AppUpdateManager(
            updateCacheDir = cacheDir,
            scope = managerScope,
            catalogState = catalogState,
            sites = sites,
            currentVersionCode = 10L,
            dispatcher = Dispatchers.Unconfined,
            fetch = { _, _, target, _ ->
                // Write corrupted bytes with matching length so SHA-256 verification fails.
                target.writeBytes("corrupted-apk-byte".toByteArray().copyOf(validBytes.size))
                DownloadResult.Success(target, false)
            },
            canInstallPackages = { true },
            openInstallSettings = {},
            launchPackageInstaller = { true },
        )

        manager.download()
        val state = manager.state.first { it !is AppUpdate.Downloading }

        assertEquals(AppUpdate.Failed(AppUpdateFailure.Verify), state)
        assertTrue(cacheDir.listFiles().orEmpty().isEmpty())
        managerScope.cancel()
    }

    @Test
    fun downloadSizeMismatchDeletesFileAndReportsFailed() = runBlocking {
        val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val validBytes = "expected-apk-bytes".toByteArray()
        val update = release(versionCode = 13L, payload = validBytes)
        val catalogState = MutableStateFlow<CatalogState>(readyCatalog(update))
        val cacheDir = temporaryFolder.newFolder("update-size-fail")

        val manager = AppUpdateManager(
            updateCacheDir = cacheDir,
            scope = managerScope,
            catalogState = catalogState,
            sites = sites,
            currentVersionCode = 10L,
            dispatcher = Dispatchers.Unconfined,
            fetch = { _, _, target, _ ->
                target.writeBytes("short".toByteArray())
                DownloadResult.Success(target, false)
            },
            canInstallPackages = { true },
            openInstallSettings = {},
            launchPackageInstaller = { true },
        )

        manager.download()
        val state = manager.state.first { it !is AppUpdate.Downloading }

        assertEquals(AppUpdate.Failed(AppUpdateFailure.Verify), state)
        assertTrue(cacheDir.listFiles().orEmpty().isEmpty())
        managerScope.cancel()
    }

    @Test
    fun cancellingDownloadLeavesNoFilesInCacheDir() = runBlocking {
        val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val update = release(versionCode = 14L)
        val catalogState = MutableStateFlow<CatalogState>(readyCatalog(update))
        val cacheDir = temporaryFolder.newFolder("update-cancel")
        val started = CompletableDeferred<Unit>()
        val hold = CompletableDeferred<Unit>()

        val manager = AppUpdateManager(
            updateCacheDir = cacheDir,
            scope = managerScope,
            catalogState = catalogState,
            sites = sites,
            currentVersionCode = 10L,
            dispatcher = Dispatchers.IO,
            fetch = { _, _: DownloadRequest, target: File, _ ->
                File(target.parentFile, "${target.name}.part").writeBytes(byteArrayOf(1, 2, 3))
                File(target.parentFile, "${target.name}.part.json").writeText("{}")
                started.complete(Unit)
                hold.await()
                DownloadResult.Cancelled(3L)
            },
            canInstallPackages = { true },
            openInstallSettings = {},
            launchPackageInstaller = { true },
        )

        manager.download()
        started.await()
        assertTrue(cacheDir.listFiles().orEmpty().isNotEmpty())

        manager.cancel()
        assertEquals(AppUpdate.Available(update), manager.state.value)
        assertTrue("cancelled download must leave no files", cacheDir.listFiles().orEmpty().isEmpty())
        managerScope.cancel()
    }

    @Test
    fun installOpensSettingsWhenUnpermittedAndLaunchesInstallerOncePermitted() = runBlocking {
        val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val payload = "real-apk-bytes".toByteArray()
        val update = release(versionCode = 15L, payload = payload)
        val catalogState = MutableStateFlow<CatalogState>(readyCatalog(update))
        val cacheDir = temporaryFolder.newFolder("update-install")
        var permitted = false
        var settingsOpened = 0
        val launchedFiles = mutableListOf<File>()

        val manager = AppUpdateManager(
            updateCacheDir = cacheDir,
            scope = managerScope,
            catalogState = catalogState,
            sites = sites,
            currentVersionCode = 10L,
            dispatcher = Dispatchers.Unconfined,
            fetch = { _, _, target, onProgress ->
                onProgress(payload.size.toLong(), payload.size.toLong())
                target.writeBytes(payload)
                DownloadResult.Success(target, false)
            },
            canInstallPackages = { permitted },
            openInstallSettings = { settingsOpened++ },
            launchPackageInstaller = { file ->
                launchedFiles += file
                true
            },
        )

        manager.download()
        val ready = manager.state.first { it is AppUpdate.Ready } as AppUpdate.Ready
        assertTrue(ready.file.isFile)

        // First install attempt without permission opens system settings and stays Ready.
        manager.install()
        assertEquals(1, settingsOpened)
        assertTrue(launchedFiles.isEmpty())
        assertEquals(ready, manager.state.value)

        // After returning from settings with permission granted, tapping install launches installer.
        permitted = true
        manager.install()
        assertEquals(1, settingsOpened)
        assertEquals(listOf(ready.file), launchedFiles)
        assertFalse(launchedFiles.single().name.endsWith(".part"))
        managerScope.cancel()
    }

    @Test
    fun automaticCheckFailureStaysNone() = runBlocking {
        val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val catalogState = MutableStateFlow<CatalogState>(CatalogState.Loading)
        val cacheDir = temporaryFolder.newFolder("update-auto-fail")
        val manager = AppUpdateManager(
            updateCacheDir = cacheDir,
            scope = managerScope,
            catalogState = catalogState,
            sites = sites,
            currentVersionCode = 10L,
            dispatcher = Dispatchers.Unconfined,
            fetch = { _, _, target, _ -> DownloadResult.Success(target, false) },
            canInstallPackages = { true },
            openInstallSettings = {},
            launchPackageInstaller = { true },
        )

        assertEquals(AppUpdate.None, manager.state.value)

        catalogState.value = CatalogState.Unreachable
        assertEquals(AppUpdate.None, manager.state.value)

        catalogState.value = readyCatalog(release(versionCode = 10L))
        assertEquals(AppUpdate.None, manager.state.value)

        catalogState.value = CatalogState.Unreachable
        assertEquals(AppUpdate.None, manager.state.value)
        managerScope.cancel()
    }

    @Test
    fun manualCheckTransitionsThroughCheckingToAvailableUpToDateAndCheckFailed() = runBlocking {
        val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val catalogState = MutableStateFlow<CatalogState>(readyCatalog(null))
        val cacheDir = temporaryFolder.newFolder("update-manual-check")
        var pendingRefresh: CompletableDeferred<Catalog?>? = null
        val manager = AppUpdateManager(
            updateCacheDir = cacheDir,
            scope = managerScope,
            catalogState = catalogState,
            refreshCatalog = { pendingRefresh!!.await() },
            sites = sites,
            currentVersionCode = 10L,
            dispatcher = Dispatchers.Unconfined,
            fetch = { _, _, target, _ -> DownloadResult.Success(target, false) },
            canInstallPackages = { true },
            openInstallSettings = {},
            launchPackageInstaller = { true },
        )

        assertEquals(AppUpdate.None, manager.state.value)

        // 1. Manual check finds a newer release.
        val newer = release(versionCode = 11L)
        pendingRefresh = CompletableDeferred()
        manager.checkForUpdate()
        assertEquals(AppUpdate.Checking, manager.state.value)
        // Cached catalog emissions during Checking must not overwrite Checking.
        catalogState.value = readyCatalog(release(versionCode = 10L))
        assertEquals(AppUpdate.Checking, manager.state.value)
        pendingRefresh.complete(readyCatalog(newer).catalog)
        assertEquals(AppUpdate.Available(newer), manager.state.value)

        // 2. Manual check with no newer release enters UpToDate.
        pendingRefresh = CompletableDeferred()
        manager.checkForUpdate()
        assertEquals(AppUpdate.Checking, manager.state.value)
        pendingRefresh.complete(readyCatalog(release(versionCode = 10L)).catalog)
        assertEquals(AppUpdate.UpToDate, manager.state.value)

        // 3. Manual check failure (network or signature error) enters CheckFailed.
        pendingRefresh = CompletableDeferred()
        manager.checkForUpdate()
        assertEquals(AppUpdate.Checking, manager.state.value)
        pendingRefresh.complete(null)
        assertEquals(AppUpdate.CheckFailed, manager.state.value)

        managerScope.cancel()
    }
}
