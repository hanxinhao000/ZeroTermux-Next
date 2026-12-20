package dev.zerotermux.app

import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zerotermux.environment.data.TermuxStorageRequests
import dev.zerotermux.environment.data.TermuxStorageResult
import dev.zerotermux.environment.data.canReadSharedStorage
import dev.zerotermux.environment.data.setupTermuxStorage
import dev.zerotermux.environment.data.systemTermuxStorageLinks
import dev.zerotermux.environment.data.termuxHomeDir
import dev.zerotermux.settings.AppPermission
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "TermuxStorage"

/**
 * Serves `termux-setup-storage`: when a request arrives it sets `~/storage` up at once if the
 * app may read shared storage, otherwise sends the user to the same all-files screen the
 * Permissions page and the Files page use ([requestPermission]) and decides when they come back.
 * Coming back without the grant drops the request, as the official app does; there is no
 * message of ours, the system screen was the question and the script prints its own result.
 */
@Composable
internal fun TermuxStorageHost(requestPermission: (AppPermission) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pending by TermuxStorageRequests.pending.collectAsStateWithLifecycle()
    var leftForSettings by remember { mutableStateOf(false) }

    suspend fun setUp(environmentId: Long) {
        val storage = File(termuxHomeDir(context.filesDir, environmentId), "storage")
        val result = withContext(Dispatchers.IO) { setupTermuxStorage(storage, systemTermuxStorageLinks(context)) }
        if (result is TermuxStorageResult.Failed) Log.w(TAG, "~/storage was not set up: ${result.reason}")
        TermuxStorageRequests.clear(environmentId)
    }

    LaunchedEffect(pending) {
        val id = pending ?: return@LaunchedEffect
        if (canReadSharedStorage(context)) {
            setUp(id)
        } else {
            leftForSettings = false
            requestPermission(AppPermission.Storage)
        }
    }

    LifecycleResumeEffect(pending) {
        val id = pending
        if (id != null && leftForSettings) {
            leftForSettings = false
            scope.launch {
                if (canReadSharedStorage(context)) setUp(id) else TermuxStorageRequests.clear(id)
            }
        }
        onPauseOrDispose { if (id != null) leftForSettings = true }
    }
}
