package dev.zerotermux.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import dev.zerotermux.R
import dev.zerotermux.common.ThemeMode
import dev.zerotermux.common.ZeroTermuxTheme
import dev.zerotermux.files.TERMUX_FILE_EDITOR
import dev.zerotermux.files.TERMUX_URL_OPENER
import dev.zerotermux.files.TermuxShareFailure
import dev.zerotermux.files.TermuxShareRequest
import dev.zerotermux.files.data.TermuxFileAccess
import dev.zerotermux.files.data.TermuxShareSave
import dev.zerotermux.files.data.editorScript
import dev.zerotermux.files.data.guestHomePath
import dev.zerotermux.files.data.saveTermuxShare
import dev.zerotermux.files.data.suggestedShareName
import dev.zerotermux.files.data.termuxDownloadsGuestDirectory
import dev.zerotermux.files.data.termuxShareRequestFrom
import dev.zerotermux.files.data.urlOpenerScript
import dev.zerotermux.files.ui.TermuxShareReceiver
import dev.zerotermux.files.ui.TermuxShareScreen
import dev.zerotermux.files.ui.failureText
import dev.zerotermux.settings.data.AppLanguages
import dev.zerotermux.settings.data.AppSettings
import dev.zerotermux.terminal.data.TerminalSessionService
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Where a file or link shared to, or opened with, the Termux environment lands (the official
 * FileReceiverActivity). Shared text and files are saved to `~/downloads` and handed to
 * `~/bin/termux-file-editor` or a session there; a shared link goes straight to
 * `~/bin/termux-url-opener`. The two manifest aliases carry the intent filters, so the
 * `disable-file-share-receiver` and `disable-file-view-receiver` properties switch them off.
 */
internal class TermuxShareReceiverActivity : ComponentActivity() {
    private var screen by mutableStateOf<TermuxShareScreen>(TermuxShareScreen.Preparing)
    private var request: TermuxShareRequest? = null
    private var access: TermuxFileAccess? = null

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLanguages.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val appearance by AppSettings.store(this).appearance.collectAsStateWithLifecycle()
            val dark = when (appearance.mode) {
                ThemeMode.System -> isSystemInDarkTheme()
                ThemeMode.Light -> false
                ThemeMode.Dark -> true
            }
            ZeroTermuxTheme(appearance.color, dark) {
                TermuxShareReceiver(
                    screen = screen,
                    onEdit = { save(it, openFolder = false) },
                    onOpenFolder = { save(it, openFolder = true) },
                    onCancel = { finish() },
                )
            }
        }
        if (savedInstanceState == null) lifecycleScope.launch { start() }
    }

    private suspend fun start() {
        val received = termuxShareRequestFrom(intent)
        val environment = TermuxFileAccess.default(this)
        if (environment == null) {
            screen = TermuxShareScreen.Message(R.string.termux_share_no_environment)
            return
        }
        request = received
        access = environment
        when (received) {
            is TermuxShareRequest.Failure -> screen = TermuxShareScreen.Message(failureMessage(received.reason))
            is TermuxShareRequest.Url -> openUrl(environment, received.url)
            is TermuxShareRequest.Stream, is TermuxShareRequest.Text -> {
                val name = withContext(Dispatchers.IO) { suggestedShareName(this@TermuxShareReceiverActivity, received) }
                screen = TermuxShareScreen.Naming(name.orEmpty())
            }
        }
    }

    private fun openUrl(environment: TermuxFileAccess, url: String) {
        val script = environment.urlOpenerScript()
        if (script == null) {
            screen = TermuxShareScreen.Message(R.string.termux_share_opener_missing, listOf("~/$TERMUX_URL_OPENER"))
            return
        }
        script.setExecutable(true)
        startService(termuxExecuteIntent(this, environment.guestHomePath(script), arguments = listOf(url)))
        finish()
    }

    private fun save(name: String, openFolder: Boolean) {
        val received = request ?: return
        val environment = access ?: return
        screen = TermuxShareScreen.Saving
        lifecycleScope.launch {
            val saved = withContext(Dispatchers.IO) {
                saveTermuxShare(filesDir, environment, received, name) { uri ->
                    contentResolver.openInputStream(Uri.parse(uri))
                }
            }
            when (saved) {
                is TermuxShareSave.Failed -> screen = TermuxShareScreen.Message(failureText(saved.failure))
                is TermuxShareSave.Saved -> if (openFolder) {
                    startService(termuxExecuteIntent(this@TermuxShareReceiverActivity, script = null, workdir = termuxDownloadsGuestDirectory()))
                    finish()
                } else {
                    runEditor(environment, saved.guestPath)
                }
            }
        }
    }

    private fun runEditor(environment: TermuxFileAccess, savedPath: String) {
        val script: File? = environment.editorScript()
        if (script == null) {
            screen = TermuxShareScreen.Message(R.string.termux_share_editor_missing, listOf("~/$TERMUX_FILE_EDITOR"))
            return
        }
        script.setExecutable(true)
        startService(termuxExecuteIntent(this, environment.guestHomePath(script), arguments = listOf(savedPath)))
        finish()
    }

    private fun failureMessage(reason: TermuxShareFailure): Int = when (reason) {
        TermuxShareFailure.NoContent -> R.string.termux_share_no_content
        TermuxShareFailure.NoData -> R.string.termux_share_no_data
        TermuxShareFailure.BadFilePath -> R.string.termux_share_bad_path
        TermuxShareFailure.Unsupported -> R.string.termux_share_unsupported
    }
}

/**
 * The terminal service's execute request, with the action and extras of the official TermuxService
 * under this app's package. [script] is a path inside the Termux environment; without one the
 * service opens a session, in [workdir] when given.
 */
internal fun termuxExecuteIntent(
    context: Context,
    script: String?,
    arguments: List<String> = emptyList(),
    workdir: String? = null,
): Intent = Intent(context, TerminalSessionService::class.java).apply {
    val prefix = context.packageName
    action = "$prefix.service_execute"
    if (script != null) data = Uri.Builder().scheme("$prefix.file").path(script).build()
    if (arguments.isNotEmpty()) putExtra("$prefix.execute.arguments", arguments.toTypedArray())
    if (workdir != null) putExtra("$prefix.execute.cwd", workdir)
}
