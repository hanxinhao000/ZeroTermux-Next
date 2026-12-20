package dev.zerotermux.terminal.data

import android.app.Service
import android.content.Intent
import android.net.Uri
import android.os.IBinder
import android.util.Log
import dev.zerotermux.environment.data.termuxHomeDir
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Properties

/**
 * The RUN_COMMAND service of the official Termux app, under this app's package. Another app
 * that holds the dangerous permission `dev.zerotermux.permission.RUN_COMMAND` starts a program
 * in a Termux environment with these extras; the request is checked, then handed to the
 * terminal service's execute path ([TerminalSessionService]). Refusals go back through the
 * caller's PendingIntent the way the official service reports them.
 */
internal object RunCommandIntents {
    const val ACTION = "dev.zerotermux.RUN_COMMAND"
    const val EXTRA_PATH = "dev.zerotermux.RUN_COMMAND_PATH"
    const val EXTRA_ARGUMENTS = "dev.zerotermux.RUN_COMMAND_ARGUMENTS"
    const val EXTRA_WORKDIR = "dev.zerotermux.RUN_COMMAND_WORKDIR"
    const val EXTRA_BACKGROUND = "dev.zerotermux.RUN_COMMAND_BACKGROUND"
    const val EXTRA_RUNNER = "dev.zerotermux.RUN_COMMAND_RUNNER"
    const val EXTRA_PENDING_INTENT = "dev.zerotermux.RUN_COMMAND_PENDING_INTENT"
}

/**
 * The first problem with a RUN_COMMAND request, in the official service's order, or null when
 * the request can go on: the action must be the service's own, a named runner must be one the
 * service knows, and the program path is mandatory. The messages are the official ones.
 */
internal fun runCommandProblem(action: String?, path: String?, runnerName: String?): String? = when {
    action != RunCommandIntents.ACTION ->
        "Invalid intent action to RunCommandService: `$action`"
    runnerName != null && runnerName != TermuxServiceActions.RUNNER_TERMINAL_SESSION &&
        runnerName != TermuxServiceActions.RUNNER_APP_SHELL ->
        "Invalid execution command runner to RunCommandService: `$runnerName`"
    path.isNullOrEmpty() ->
        "Mandatory extra missing to RunCommandService: \"${RunCommandIntents.EXTRA_PATH}\""
    else -> null
}

/** The refusal the official service gives when `allow-external-apps` is not true. */
internal const val EXTERNAL_APPS_REFUSED =
    "ZeroTermux-Next requires `allow-external-apps` property to be set to `true` in `~/.termux/termux.properties` file."

/**
 * Whether the environment whose home is [home] allows other apps to run commands in it: its
 * `termux.properties` (in `~/.termux` or `~/.config/termux`) sets `allow-external-apps` to true.
 * A symbolic link is not followed, so the setting must be the environment's own file. Missing
 * or unreadable means not allowed.
 */
internal fun allowExternalAppsIn(home: File): Boolean {
    val file = listOf(
        File(home, ".termux/termux.properties"),
        File(home, ".config/termux/termux.properties"),
    ).firstOrNull { it.isFile && !Files.isSymbolicLink(it.toPath()) } ?: return false
    val properties = Properties()
    return try {
        file.inputStream().use { properties.load(it) }
        properties.getProperty("allow-external-apps")?.trim()?.equals("true", ignoreCase = true) == true
    } catch (e: IOException) {
        Log.w(TAG, "termux.properties of the environment could not be read", e)
        false
    }
}

private const val TAG = "RunCommandService"

internal class RunCommandService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        handle(intent)
        stopSelf(startId)
        return START_NOT_STICKY
    }

    private fun handle(intent: Intent?) {
        if (intent == null) return
        val pending = termuxPendingResult(intent, RunCommandIntents.EXTRA_PENDING_INTENT)
        val refuse = { reason: String ->
            Log.w(TAG, "RUN_COMMAND refused: $reason")
            pending?.let { sendTermuxResult(this, it, termuxFailureBundle(reason)) }
        }
        val path = intent.getStringExtra(RunCommandIntents.EXTRA_PATH)
        val runnerName = intent.getStringExtra(RunCommandIntents.EXTRA_RUNNER)
        val problem = runCommandProblem(intent.action, path, runnerName)
        if (problem != null || path == null) {
            refuse(problem ?: MANDATORY_PATH)
            return
        }
        val place = environmentFor(path)
        if (place == null) {
            refuse(NOT_IN_ENVIRONMENT)
            return
        }
        // The policy belongs to the environment the program runs in, like its other settings.
        if (!allowExternalAppsIn(termuxHomeDir(filesDir, place.environmentId))) {
            refuse(EXTERNAL_APPS_REFUSED)
            return
        }
        val forward = Intent(this, TerminalSessionService::class.java)
            .setAction(TermuxServiceActions.EXECUTE)
            .setData(Uri.parse("${TermuxServiceActions.DATA_SCHEME}:$path"))
            .putExtra(TermuxServiceActions.EXTRA_ARGUMENTS, intent.getStringArrayExtra(RunCommandIntents.EXTRA_ARGUMENTS))
            .putExtra(TermuxServiceActions.EXTRA_CWD, intent.getStringExtra(RunCommandIntents.EXTRA_WORKDIR))
            .putExtra(TermuxServiceActions.EXTRA_BACKGROUND, intent.getBooleanExtra(RunCommandIntents.EXTRA_BACKGROUND, false))
            .putExtra(TermuxServiceActions.EXTRA_RUNNER, runnerName)
            .putExtra(TermuxServiceActions.EXTRA_PENDING_INTENT, pending)
        try {
            startService(forward)
        } catch (e: IllegalStateException) {
            // The system refused a background start of the service that runs the program.
            refuse("the terminal service could not be started: ${e.message}")
        }
    }

    /** The environment an executable path is inside, by its canonical location. */
    private fun environmentFor(executable: String): EnvironmentPath? {
        val root = File(filesDir, "environments").canonicalPath
        return environmentPathOf(root, File(executable).canonicalPath)
    }

    private companion object {
        const val NOT_IN_ENVIRONMENT = "the executable is not inside a Termux environment"
        const val MANDATORY_PATH = "Mandatory extra missing to RunCommandService: \"${RunCommandIntents.EXTRA_PATH}\""
    }
}
