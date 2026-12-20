package dev.zerotermux.terminal.data

import android.app.Notification
import android.app.Service
import android.content.Intent
import android.net.Uri
import android.os.IBinder
import android.util.Log
import androidx.core.app.ServiceCompat
import dev.zerotermux.R
import dev.zerotermux.environment.TermuxGuestPaths
import dev.zerotermux.environment.data.GuestLookup
import dev.zerotermux.environment.data.GuestPathLookup
import dev.zerotermux.environment.data.readTermuxProperties
import dev.zerotermux.environment.data.termuxEnvDir
import java.io.File

/**
 * The RUN_COMMAND service of the official Termux app, under this app's package. Another app
 * that holds the dangerous permission `dev.zerotermux.permission.RUN_COMMAND` starts a program
 * in a Termux environment with these extras; the request is checked in the official order, then
 * handed to the terminal service's execute path ([TerminalSessionService]). Problems go back
 * through the caller's PendingIntent or result directory the way the official service reports
 * them (termux-app e61a5be, `RunCommandService`).
 */
internal object RunCommandIntents {
    const val ACTION = "dev.zerotermux.RUN_COMMAND"
    const val EXTRA_PATH = "dev.zerotermux.RUN_COMMAND_PATH"
    const val EXTRA_ARGUMENTS = "dev.zerotermux.RUN_COMMAND_ARGUMENTS"
    const val EXTRA_REPLACE_COMMA_ALTERNATIVE_CHARS = "dev.zerotermux.RUN_COMMAND_REPLACE_COMMA_ALTERNATIVE_CHARS_IN_ARGUMENTS"
    const val EXTRA_COMMA_ALTERNATIVE_CHARS = "dev.zerotermux.RUN_COMMAND_COMMA_ALTERNATIVE_CHARS_IN_ARGUMENTS"
    const val EXTRA_STDIN = "dev.zerotermux.RUN_COMMAND_STDIN"
    const val EXTRA_WORKDIR = "dev.zerotermux.RUN_COMMAND_WORKDIR"
    const val EXTRA_BACKGROUND = "dev.zerotermux.RUN_COMMAND_BACKGROUND"
    const val EXTRA_RUNNER = "dev.zerotermux.RUN_COMMAND_RUNNER"
    const val EXTRA_BACKGROUND_CUSTOM_LOG_LEVEL = "dev.zerotermux.RUN_COMMAND_BACKGROUND_CUSTOM_LOG_LEVEL"
    const val EXTRA_SESSION_ACTION = "dev.zerotermux.RUN_COMMAND_SESSION_ACTION"
    const val EXTRA_SHELL_NAME = "dev.zerotermux.RUN_COMMAND_SHELL_NAME"
    const val EXTRA_SHELL_CREATE_MODE = "dev.zerotermux.RUN_COMMAND_SHELL_CREATE_MODE"
    const val EXTRA_COMMAND_LABEL = "dev.zerotermux.RUN_COMMAND_COMMAND_LABEL"
    const val EXTRA_COMMAND_DESCRIPTION = "dev.zerotermux.RUN_COMMAND_COMMAND_DESCRIPTION"
    const val EXTRA_COMMAND_HELP = "dev.zerotermux.RUN_COMMAND_COMMAND_HELP"
    const val EXTRA_PENDING_INTENT = "dev.zerotermux.RUN_COMMAND_PENDING_INTENT"
    const val EXTRA_RESULT_DIRECTORY = "dev.zerotermux.RUN_COMMAND_RESULT_DIRECTORY"
    const val EXTRA_RESULT_SINGLE_FILE = "dev.zerotermux.RUN_COMMAND_RESULT_SINGLE_FILE"
    const val EXTRA_RESULT_FILE_BASENAME = "dev.zerotermux.RUN_COMMAND_RESULT_FILE_BASENAME"
    const val EXTRA_RESULT_FILE_OUTPUT_FORMAT = "dev.zerotermux.RUN_COMMAND_RESULT_FILE_OUTPUT_FORMAT"
    const val EXTRA_RESULT_FILE_ERROR_FORMAT = "dev.zerotermux.RUN_COMMAND_RESULT_FILE_ERROR_FORMAT"
    const val EXTRA_RESULT_FILES_SUFFIX = "dev.zerotermux.RUN_COMMAND_RESULT_FILES_SUFFIX"

    /** The comma an `am` caller writes when a comma belongs to an argument: U+201A, which stands for "," once replaced. */
    const val COMMA_ALTERNATIVE = "\u201A"
    const val COMMA_NORMAL = ","

    const val API_HELP_URL = "https://github.com/termux/termux-app/wiki/RUN_COMMAND-Intent"
    const val API_HELP = "Visit $API_HELP_URL for more info on RUN_COMMAND Intent usage."
}

/** The refusal the official service gives when `allow-external-apps` is not true. */
internal const val EXTERNAL_APPS_REFUSED =
    "ZeroTermux-Next requires `allow-external-apps` property to be set to `true` in `~/.termux/termux.properties` file."

/**
 * The first problem with a RUN_COMMAND request that the official service finds before it has
 * read the caller's PendingIntent, or null when the request can go on: the action must be the
 * service's own and a named runner one the service knows. Nothing goes back to the caller for
 * these, as in the official service. The messages are the official ones.
 */
internal fun runCommandProblem(action: String?, runnerName: String?): String? = when {
    action != RunCommandIntents.ACTION ->
        "Invalid intent action to RunCommandService: `$action`"
    runnerName != null && runnerName != TermuxServiceActions.RUNNER_TERMINAL_SESSION &&
        runnerName != TermuxServiceActions.RUNNER_APP_SHELL ->
        "Invalid execution command runner to RunCommandService: `$runnerName`"
    else -> null
}

/** The mandatory-extra message of the official service for a missing or empty program path. */
internal const val MANDATORY_PATH_MISSING = "Mandatory extra missing to RunCommandService: \"${RunCommandIntents.EXTRA_PATH}\""

/**
 * Applies the comma substitution an `am` caller needs for arguments that contain a comma: the
 * alternative characters (the caller's, or U+201A) become commas again. Null stays null.
 */
internal fun replaceCommaAlternative(arguments: List<String>?, alternative: String?): List<String>? {
    val from = alternative.orNullIfEmpty() ?: RunCommandIntents.COMMA_ALTERNATIVE
    return arguments?.map { it.replace(from, RunCommandIntents.COMMA_NORMAL) }
}

/**
 * Expands the leading `$PREFIX` and `~` of a path the way the official service does, then makes
 * it absolute and lexically canonical. Paths in the environment are resolved by
 * [GuestPathLookup], which follows its links, so only `.`, `..` and repeated slashes are folded.
 */
internal fun canonicalTermuxPath(path: String): String {
    val expanded = when {
        path == "\$PREFIX" -> "${TermuxGuestPaths.FILES}/usr"
        path.startsWith("\$PREFIX/") -> "${TermuxGuestPaths.FILES}/usr/" + path.removePrefix("\$PREFIX/")
        path == "~/" -> TermuxGuestPaths.HOME
        path.startsWith("~/") -> TermuxGuestPaths.HOME + "/" + path.removePrefix("~/")
        else -> path
    }
    val parts = ArrayDeque<String>()
    for (part in expanded.split('/')) {
        when (part) {
            "", "." -> Unit
            ".." -> parts.removeLastOrNull()
            else -> parts.addLast(part)
        }
    }
    return "/" + parts.joinToString("/")
}

/**
 * Makes the directory [guestPath] names, with the parents it lacks, the way `mkdirs` does. The
 * path is canonical, so what is missing is plain names below the nearest directory that
 * exists; null when that directory is not inside the environment. The result may still not be
 * a directory when the create failed.
 */
internal fun createGuestDirectories(lookup: GuestPathLookup, guestPath: String): File? {
    var existing = guestPath
    val missing = ArrayDeque<String>()
    while (true) {
        when (val found = lookup.lookup(existing)) {
            is GuestLookup.Existing -> {
                if (!found.file.isDirectory) return null
                val target = missing.fold(found.file) { directory, name -> File(directory, name) }
                if (missing.isNotEmpty()) target.mkdirs()
                return target
            }
            is GuestLookup.Refused -> return null
            is GuestLookup.Creatable, GuestLookup.Missing -> {
                if (existing == "/") return null
                missing.addFirst(existing.substringAfterLast('/'))
                existing = existing.substringBeforeLast('/').ifEmpty { "/" }
            }
        }
    }
}

private fun fileError(code: Int, message: String) = TermuxResultError(code, message, FILE_ERROR_TYPE)

/**
 * The official check of the program of a request: a regular file that can be read and run. A
 * missing run bit is set on the way, as the official service does for a file it owns. Returns the
 * first problem, in the official words, or null.
 */
internal fun programProblem(lookup: GuestPathLookup, guestPath: String): TermuxResultError? {
    val file = when (val found = lookup.lookup(guestPath)) {
        is GuestLookup.Existing -> found.file
        else -> return fileError(150, "The executable regular file not found at path \"$guestPath\".")
    }
    if (!file.isFile) return fileError(152, "Non-regular file found at executable file path \"$guestPath\".")
    if (!file.canExecute()) file.setExecutable(true, true)
    if (!file.canRead()) file.setReadable(true, true)
    if (!file.canRead()) {
        return fileError(401, "The executable regular file at path \"$guestPath\" is not readable. Permission Denied.")
    }
    if (!file.canExecute()) {
        return fileError(405, "The executable regular file at path \"$guestPath\" is not executable. Permission Denied.")
    }
    return null
}

/**
 * The official check of a requested working directory: it is created when it is missing and
 * lies inside the environment's files, and has to be a directory that can be read and written.
 * Returns the first problem, in the official words, or null.
 */
internal fun workingDirectoryProblem(lookup: GuestPathLookup, guestPath: String): TermuxResultError? {
    val file = when (val found = lookup.lookup(guestPath)) {
        is GuestLookup.Existing -> found.file
        is GuestLookup.Creatable, GuestLookup.Missing -> {
            val created = createGuestDirectories(lookup, guestPath)
                ?: return fileError(150, "The working directory not found at path \"$guestPath\".")
            if (!created.isDirectory) return fileError(250, "Creating working directory file failed at path \"$guestPath\".")
            created
        }
        else -> return fileError(150, "The working directory not found at path \"$guestPath\".")
    }
    if (!file.isDirectory) return fileError(154, "Non-directory file found at working directory path \"$guestPath\".")
    if (!file.canRead()) file.setReadable(true, true)
    if (!file.canWrite()) file.setWritable(true, true)
    if (!file.canRead()) {
        return fileError(401, "The working directory at path \"$guestPath\" is not readable. Permission Denied.")
    }
    if (!file.canWrite()) {
        return fileError(403, "The working directory at path \"$guestPath\" is not writable. Permission Denied.")
    }
    return null
}

private const val TAG = "RunCommandService"

internal class RunCommandService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Callers start this service with startForegroundService, as the official wiki tells them
        // to; the system kills a service that does not then call startForeground.
        ensureSessionsChannel(this)
        ServiceCompat.startForeground(this, RUN_COMMAND_NOTIFICATION_ID, notification(), sessionsForegroundType())
        handle(intent)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        return START_NOT_STICKY
    }

    private fun notification(): Notification =
        Notification.Builder(this, SESSIONS_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_terminal)
            .setContentTitle(getString(R.string.app_name))
            .setShowWhen(false)
            .build()

    private fun handle(intent: Intent?) {
        if (intent == null) return
        val runnerName = intent.getStringExtra(RunCommandIntents.EXTRA_RUNNER).orNullIfEmpty()
            ?: if (intent.getBooleanExtra(RunCommandIntents.EXTRA_BACKGROUND, false)) {
                TermuxServiceActions.RUNNER_APP_SHELL
            } else {
                TermuxServiceActions.RUNNER_TERMINAL_SESSION
            }
        // The official service reads the caller's PendingIntent after these two checks, so it
        // has nowhere to report them; they are only logged.
        runCommandProblem(intent.action, runnerName)?.let {
            Log.w(TAG, "RUN_COMMAND refused: $it")
            return
        }
        val pending = termuxPendingResult(intent, RunCommandIntents.EXTRA_PENDING_INTENT)
        val files = resultFilesOf(intent)
        val rawPath = intent.getStringExtra(RunCommandIntents.EXTRA_PATH).orNullIfEmpty()
        val place = rawPath?.let { placeOfProgram(this, canonicalTermuxPath(it)) }
        // The policy belongs to the environment the program runs in, like its other settings.
        // A request that names no environment is judged by the default one.
        val environmentId = place?.environmentId ?: defaultTermuxEnvironmentId(this)
        if (environmentId == null) {
            Log.w(TAG, "RUN_COMMAND refused: $NOT_IN_ENVIRONMENT")
            pending?.let { sendTermuxResult(this, it, termuxFailure(NOT_IN_ENVIRONMENT)) }
            return
        }
        if (!readTermuxProperties(filesDir, environmentId).allowExternalApps) {
            // No result file is written for this refusal: the caller chooses where the files go,
            // and may not touch the environment before the person has allowed external apps.
            Log.w(TAG, "RUN_COMMAND refused: $EXTERNAL_APPS_REFUSED")
            pending?.let { sendTermuxResult(this, it, termuxFailure(EXTERNAL_APPS_REFUSED)) }
            return
        }
        val delivery = ResultDelivery(this, pending, files, environmentId)
        fun refuse(message: String, error: TermuxResultError = TermuxResultError(ERRNO_FAILED, message)) {
            Log.w(TAG, "RUN_COMMAND refused: ${error.message}")
            delivery.deliver(termuxFailureOf(error), rawPath.orEmpty())
        }
        if (rawPath == null) {
            refuse(MANDATORY_PATH_MISSING)
            return
        }
        if (place == null) {
            refuse(NOT_IN_ENVIRONMENT)
            return
        }
        val lookup = GuestPathLookup(termuxEnvDir(filesDir, place.environmentId))
        programProblem(lookup, place.guestPath)?.let {
            refuse(it.message, it)
            return
        }
        val workdir = intent.getStringExtra(RunCommandIntents.EXTRA_WORKDIR).orNullIfEmpty()?.let(::canonicalTermuxPath)
        if (workdir != null) {
            workingDirectoryProblem(lookup, workdir)?.let {
                refuse(it.message, it)
                return
            }
        }
        val given = intent.getStringArrayExtra(RunCommandIntents.EXTRA_ARGUMENTS)?.toList()?.takeIf { it.isNotEmpty() }
        val arguments = if (intent.getBooleanExtra(RunCommandIntents.EXTRA_REPLACE_COMMA_ALTERNATIVE_CHARS, false)) {
            replaceCommaAlternative(given, intent.getStringExtra(RunCommandIntents.EXTRA_COMMA_ALTERNATIVE_CHARS))
        } else {
            given
        }
        val forward = Intent(this, TerminalSessionService::class.java)
            .setAction(TermuxServiceActions.EXECUTE)
            .setData(Uri.Builder().scheme(TermuxServiceActions.DATA_SCHEME).path(canonicalTermuxPath(rawPath)).build())
            .putExtra(TermuxServiceActions.EXTRA_ARGUMENTS, arguments?.toTypedArray())
            .putExtra(TermuxServiceActions.EXTRA_STDIN, intent.getStringExtra(RunCommandIntents.EXTRA_STDIN).orNullIfEmpty())
            .putExtra(TermuxServiceActions.EXTRA_CWD, workdir)
            .putExtra(TermuxServiceActions.EXTRA_RUNNER, runnerName)
            .putExtra(
                TermuxServiceActions.EXTRA_BACKGROUND_CUSTOM_LOG_LEVEL,
                intent.getStringExtra(RunCommandIntents.EXTRA_BACKGROUND_CUSTOM_LOG_LEVEL).orNullIfEmpty()
                    ?.toIntOrNull()?.toString(),
            )
            .putExtra(TermuxServiceActions.EXTRA_SESSION_ACTION, intent.getStringExtra(RunCommandIntents.EXTRA_SESSION_ACTION))
            .putExtra(TermuxServiceActions.EXTRA_SHELL_NAME, intent.getStringExtra(RunCommandIntents.EXTRA_SHELL_NAME).orNullIfEmpty())
            .putExtra(
                TermuxServiceActions.EXTRA_SHELL_CREATE_MODE,
                intent.getStringExtra(RunCommandIntents.EXTRA_SHELL_CREATE_MODE).orNullIfEmpty(),
            )
            .putExtra(
                TermuxServiceActions.EXTRA_LABEL,
                intent.getStringExtra(RunCommandIntents.EXTRA_COMMAND_LABEL).orNullIfEmpty() ?: RUN_COMMAND_LABEL,
            )
            .putExtra(
                TermuxServiceActions.EXTRA_COMMAND_DESCRIPTION,
                intent.getStringExtra(RunCommandIntents.EXTRA_COMMAND_DESCRIPTION).orNullIfEmpty(),
            )
            .putExtra(TermuxServiceActions.EXTRA_COMMAND_HELP, intent.getStringExtra(RunCommandIntents.EXTRA_COMMAND_HELP).orNullIfEmpty())
            .putExtra(TermuxServiceActions.EXTRA_PLUGIN_API_HELP, RunCommandIntents.API_HELP)
            .putExtra(TermuxServiceActions.EXTRA_PENDING_INTENT, pending)
        files?.let {
            forward.putExtra(TermuxServiceActions.EXTRA_RESULT_DIRECTORY, it.directory)
                .putExtra(TermuxServiceActions.EXTRA_RESULT_SINGLE_FILE, it.singleFile)
                .putExtra(TermuxServiceActions.EXTRA_RESULT_FILE_BASENAME, it.basename)
                .putExtra(TermuxServiceActions.EXTRA_RESULT_FILE_OUTPUT_FORMAT, it.outputFormat)
                .putExtra(TermuxServiceActions.EXTRA_RESULT_FILE_ERROR_FORMAT, it.errorFormat)
                .putExtra(TermuxServiceActions.EXTRA_RESULT_FILES_SUFFIX, it.suffix)
        }
        try {
            startForegroundService(forward)
        } catch (e: IllegalStateException) {
            // The system refused a background start of the service that runs the program.
            refuse("Failed to start TermuxService while app is in background due to android bg restrictions.")
        }
    }

    /** The result directory request of [intent], null when it names none; the files are written only once the request is allowed. */
    private fun resultFilesOf(intent: Intent): TermuxResultFiles? {
        val directory = intent.getStringExtra(RunCommandIntents.EXTRA_RESULT_DIRECTORY).orNullIfEmpty() ?: return null
        return TermuxResultFiles(
            directory = directory,
            singleFile = intent.getBooleanExtra(RunCommandIntents.EXTRA_RESULT_SINGLE_FILE, false),
            basename = intent.getStringExtra(RunCommandIntents.EXTRA_RESULT_FILE_BASENAME).orNullIfEmpty(),
            outputFormat = intent.getStringExtra(RunCommandIntents.EXTRA_RESULT_FILE_OUTPUT_FORMAT).orNullIfEmpty(),
            errorFormat = intent.getStringExtra(RunCommandIntents.EXTRA_RESULT_FILE_ERROR_FORMAT).orNullIfEmpty(),
            suffix = intent.getStringExtra(RunCommandIntents.EXTRA_RESULT_FILES_SUFFIX).orNullIfEmpty(),
        )
    }

    private companion object {
        /** The official run-command notification id. */
        const val RUN_COMMAND_NOTIFICATION_ID = 1338
        const val NOT_IN_ENVIRONMENT = "the executable is not inside a Termux environment"
        const val RUN_COMMAND_LABEL = "RUN_COMMAND Execution Intent Command"
    }
}
