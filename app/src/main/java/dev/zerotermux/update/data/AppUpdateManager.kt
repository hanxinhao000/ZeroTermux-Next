package dev.zerotermux.update.data

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import dev.zerotermux.BuildConfig
import dev.zerotermux.catalog.AppRelease
import dev.zerotermux.catalog.Catalog
import dev.zerotermux.catalog.CatalogState
import dev.zerotermux.common.RepairMode
import dev.zerotermux.common.RepairSession
import dev.zerotermux.download.DownloadRequest
import dev.zerotermux.download.DownloadResult
import dev.zerotermux.download.DownloadSite
import dev.zerotermux.download.NetworkState
import dev.zerotermux.download.data.fetchDownload
import dev.zerotermux.download.data.resolveDownloadTarget
import dev.zerotermux.download.data.sha256Hex
import dev.zerotermux.update.AppUpdate
import dev.zerotermux.update.AppUpdateFailure
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Tracks app updates advertised in the signed catalog, downloads the APK into the app cache
 * directory through the shared segmented downloader, verifies size and SHA-256, and hands the
 * verified package to the system installer (or opens the unknown-app-sources settings page when
 * permission has not been granted yet).
 */
internal class AppUpdateManager(
    private val updateCacheDir: File,
    private val scope: CoroutineScope,
    private val catalogState: StateFlow<CatalogState>,
    private val refreshCatalog: suspend () -> Catalog? = { null },
    private val sites: List<DownloadSite>,
    private val currentVersionCode: Long = BuildConfig.VERSION_CODE.toLong(),
    private val networkState: StateFlow<NetworkState>? = null,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val fetch: suspend (List<DownloadSite>, DownloadRequest, File, (Long, Long) -> Unit) -> DownloadResult =
        { siteList, request, target, onProgress ->
            fetchDownload(siteList, request, target, networkState, onProgress)
        },
    private val canInstallPackages: () -> Boolean,
    private val openInstallSettings: () -> Unit,
    private val launchPackageInstaller: (File) -> Boolean,
    /**
     * Repair mode skips the automatic check: catalog refreshes are not evaluated while a
     * session runs, and the catalog as it stands then is evaluated when the session ends.
     */
    private val repairMode: StateFlow<RepairSession?> = RepairMode.session,
) {
    private val _state = MutableStateFlow<AppUpdate>(AppUpdate.None)
    val state: StateFlow<AppUpdate> = _state

    private var activeRelease: AppRelease? = null
    private var checkJob: Job? = null
    private var downloadJob: Job? = null

    init {
        if (repairMode.value == null) evaluate(catalogState.value)
        scope.launch {
            combine(catalogState, repairMode) { catalog, repair -> catalog.takeIf { repair == null } }
                .collect { catalog -> catalog?.let(::evaluate) }
        }
    }

    /**
     * Re-fetches the catalog and transitions through [AppUpdate.Checking] to [AppUpdate.Available],
     * [AppUpdate.UpToDate], or [AppUpdate.CheckFailed]. Only manual checks emit [AppUpdate.UpToDate]
     * and [AppUpdate.CheckFailed].
     */
    fun checkForUpdate() {
        if (sites.isEmpty()) return
        val current = _state.value
        if (current is AppUpdate.Checking || current is AppUpdate.Downloading || current is AppUpdate.Ready) {
            return
        }
        checkJob?.cancel()
        _state.value = AppUpdate.Checking
        checkJob = scope.launch {
            val fresh = refreshCatalog()
            if (fresh == null) {
                _state.value = AppUpdate.CheckFailed
                return@launch
            }
            val candidate = fresh.app?.takeIf { it.versionCode > currentVersionCode }
            if (candidate == null) {
                activeRelease = null
                clearCacheDir()
                _state.value = AppUpdate.UpToDate
            } else {
                activeRelease = candidate
                clearCacheDir()
                _state.value = AppUpdate.Available(candidate)
            }
        }
    }

    /** Downloads the currently advertised update into [updateCacheDir] and verifies it. */
    fun download() {
        if (sites.isEmpty()) return
        val release = activeRelease ?: return
        val current = _state.value
        if (current is AppUpdate.Checking || current is AppUpdate.Downloading || current is AppUpdate.Ready) return
        val (siteList, path) = resolveDownloadTarget(release.url, sites)
            ?: run {
                _state.value = AppUpdate.Failed(AppUpdateFailure.Unreachable)
                return
            }
        if (siteList.isEmpty()) {
            _state.value = AppUpdate.Failed(AppUpdateFailure.Unreachable)
            return
        }
        downloadJob?.cancel()
        val target = apkFileFor(release)
        _state.value = AppUpdate.Downloading(0L, release.sizeBytes)
        downloadJob = scope.launch(dispatcher) {
            updateCacheDir.mkdirs()
            val request = DownloadRequest(
                path = path,
                sha256 = release.sha256,
                size = release.sizeBytes,
            )
            val result = try {
                fetch(siteList, request, target) { done, total ->
                    if (_state.value is AppUpdate.Downloading) {
                        _state.value = AppUpdate.Downloading(done, total)
                    }
                }
            } catch (e: CancellationException) {
                deleteDownloadArtifacts(target)
                throw e
            }
            if (activeRelease != release) {
                deleteDownloadArtifacts(target)
                return@launch
            }
            _state.value = when (result) {
                is DownloadResult.Success -> verifyDownloadedFile(result.file, release)
                is DownloadResult.Cancelled -> {
                    deleteDownloadArtifacts(target)
                    AppUpdate.Available(release)
                }
                is DownloadResult.ChecksumMismatch -> {
                    deleteDownloadArtifacts(target)
                    AppUpdate.Failed(AppUpdateFailure.Verify)
                }
                is DownloadResult.InsufficientSpace -> AppUpdate.Failed(AppUpdateFailure.Space)
                is DownloadResult.NoProgress -> AppUpdate.Failed(AppUpdateFailure.NoProgress)
                is DownloadResult.IoError -> AppUpdate.Failed(AppUpdateFailure.Failed)
            }
        }
    }

    /**
     * Cancels any active download and removes partial or finished files from [updateCacheDir].
     */
    fun cancel() {
        val job = downloadJob
        downloadJob = null
        job?.cancel()
        clearCacheDir()
        val release = activeRelease
        _state.value = if (release != null) AppUpdate.Available(release) else AppUpdate.None
    }

    /**
     * Launches the system package installer for a verified update, or opens the system settings
     * page for unknown app sources when install permission is not yet granted.
     */
    fun install() {
        if (sites.isEmpty()) return
        val ready = _state.value as? AppUpdate.Ready ?: return
        if (!ready.file.isFile) {
            val release = activeRelease
            _state.value = if (release != null) AppUpdate.Available(release) else AppUpdate.None
            return
        }
        if (!canInstallPackages()) {
            openInstallSettings()
            return
        }
        if (!launchPackageInstaller(ready.file)) {
            _state.value = AppUpdate.Failed(AppUpdateFailure.Failed)
        }
    }

    private fun evaluate(catalog: CatalogState) {
        if (sites.isEmpty()) {
            activeRelease = null
            checkJob?.cancel()
            checkJob = null
            downloadJob?.cancel()
            downloadJob = null
            _state.value = AppUpdate.None
            return
        }
        // Let an in-flight manual check finish without intermediate catalog emissions overwriting Checking.
        if (_state.value is AppUpdate.Checking) return
        when (catalog) {
            is CatalogState.Unconfigured -> {
                activeRelease = null
                checkJob?.cancel()
                checkJob = null
                downloadJob?.cancel()
                downloadJob = null
                clearCacheDir()
                _state.value = AppUpdate.None
            }
            is CatalogState.Loading, is CatalogState.Unreachable -> {
                // Keep any active download/ready state while a refresh is in flight or offline.
            }
            is CatalogState.Ready -> {
                val candidate = catalog.catalog.app?.takeIf { it.versionCode > currentVersionCode }
                if (candidate == null) {
                    activeRelease = null
                    downloadJob?.cancel()
                    downloadJob = null
                    clearCacheDir()
                    _state.value = AppUpdate.None
                    return
                }
                val previous = activeRelease
                if (previous == candidate) {
                    val current = _state.value
                    if (current is AppUpdate.Downloading || current is AppUpdate.Ready) return
                }
                activeRelease = candidate
                downloadJob?.cancel()
                downloadJob = null
                clearCacheDir()
                _state.value = AppUpdate.Available(candidate)
            }
        }
    }

    private suspend fun verifyDownloadedFile(file: File, release: AppRelease): AppUpdate =
        withContext(dispatcher) {
            val valid = try {
                file.isFile &&
                    file.length() == release.sizeBytes &&
                    sha256Hex(file) == release.sha256
            } catch (_: IOException) {
                false
            }
            if (valid) {
                AppUpdate.Ready(file)
            } else {
                deleteDownloadArtifacts(file)
                AppUpdate.Failed(AppUpdateFailure.Verify)
            }
        }

    private fun apkFileFor(release: AppRelease): File =
        File(updateCacheDir, "zerotermux-update-${release.versionCode}.apk")

    private fun deleteDownloadArtifacts(target: File) {
        target.delete()
        File(target.parentFile, "${target.name}.part").delete()
        File(target.parentFile, "${target.name}.part.json").delete()
    }

    private fun clearCacheDir() {
        updateCacheDir.listFiles()?.forEach { it.delete() }
    }

    companion object {
        private const val CACHE_DIR_NAME = "app-update"
        private const val APK_MIME_TYPE = "application/vnd.android.package-archive"

        fun cacheDir(context: Context): File = File(context.cacheDir, CACHE_DIR_NAME)

        fun create(
            context: Context,
            scope: CoroutineScope,
            catalogState: StateFlow<CatalogState>,
            refreshCatalog: suspend () -> Catalog? = { null },
            sites: List<DownloadSite>,
            networkState: StateFlow<NetworkState>?,
        ): AppUpdateManager {
            val app = context.applicationContext
            return AppUpdateManager(
                updateCacheDir = cacheDir(app),
                scope = scope,
                catalogState = catalogState,
                refreshCatalog = refreshCatalog,
                sites = sites,
                networkState = networkState,
                canInstallPackages = { app.packageManager.canRequestPackageInstalls() },
                openInstallSettings = { openUnknownAppSourcesSettings(app) },
                launchPackageInstaller = { apk -> startApkInstall(app, apk) },
            )
        }

        private fun openUnknownAppSourcesSettings(context: Context) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(intent)
            } catch (_: ActivityNotFoundException) {
                // Settings activity unavailable on this device.
            }
        }

        private fun startApkInstall(context: Context, apkFile: File): Boolean {
            val authority = "${context.packageName}.hostfiles"
            val uri = try {
                FileProvider.getUriForFile(context, authority, apkFile)
            } catch (_: IllegalArgumentException) {
                return false
            }
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, APK_MIME_TYPE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            return try {
                context.startActivity(intent)
                true
            } catch (_: ActivityNotFoundException) {
                false
            }
        }
    }
}
