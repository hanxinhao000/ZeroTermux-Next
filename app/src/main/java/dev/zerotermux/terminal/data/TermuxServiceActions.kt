package dev.zerotermux.terminal.data

/**
 * The intents the terminal service answers. The official Termux service names its own with
 * `com.termux`; these are the same names under this app's package (TermuxConstants derives
 * them, and the package mapping of the Termux environment renames the scripts' targets to
 * match). termux-wake-lock, termux-wake-unlock and the background commands of the plugins
 * reach the service through them.
 */
internal object TermuxServiceActions {
    const val EXECUTE = "dev.zerotermux.service_execute"
    const val STOP = "dev.zerotermux.service_stop"
    const val WAKE_LOCK = "dev.zerotermux.service_wake_lock"
    const val WAKE_UNLOCK = "dev.zerotermux.service_wake_unlock"

    /** The program's data URI scheme; the path after the colon is the executable. */
    const val DATA_SCHEME = "dev.zerotermux.file"

    const val EXTRA_ARGUMENTS = "dev.zerotermux.execute.arguments"
    const val EXTRA_CWD = "dev.zerotermux.execute.cwd"
    const val EXTRA_BACKGROUND = "dev.zerotermux.execute.background"
    const val EXTRA_RUNNER = "dev.zerotermux.execute.runner"
    const val EXTRA_PENDING_INTENT = "dev.zerotermux.execute.pending_intent"
    const val EXTRA_STDIN = "dev.zerotermux.execute.stdin"
    const val EXTRA_BACKGROUND_CUSTOM_LOG_LEVEL = "dev.zerotermux.execute.background_custom_log_level"
    const val EXTRA_SESSION_ACTION = "dev.zerotermux.execute.session_action"
    const val EXTRA_SHELL_NAME = "dev.zerotermux.execute.shell_name"
    const val EXTRA_SHELL_CREATE_MODE = "dev.zerotermux.execute.shell_create_mode"
    const val EXTRA_LABEL = "dev.zerotermux.execute.command_label"
    const val EXTRA_COMMAND_DESCRIPTION = "dev.zerotermux.execute.command_description"
    const val EXTRA_COMMAND_HELP = "dev.zerotermux.execute.command_help"
    const val EXTRA_PLUGIN_API_HELP = "dev.zerotermux.execute.plugin_api_help"
    const val EXTRA_RESULT_DIRECTORY = "dev.zerotermux.execute.result_directory"
    const val EXTRA_RESULT_SINGLE_FILE = "dev.zerotermux.execute.result_single_file"
    const val EXTRA_RESULT_FILE_BASENAME = "dev.zerotermux.execute.result_file_basename"
    const val EXTRA_RESULT_FILE_OUTPUT_FORMAT = "dev.zerotermux.execute.result_file_output_format"
    const val EXTRA_RESULT_FILE_ERROR_FORMAT = "dev.zerotermux.execute.result_file_error_format"
    const val EXTRA_RESULT_FILES_SUFFIX = "dev.zerotermux.execute.result_files_suffix"

    /** Key of the result bundle a background command sends back through its PendingIntent. */
    const val RESULT_EXTRA = "result"

    const val RUNNER_TERMINAL_SESSION = "terminal-session"
    const val RUNNER_APP_SHELL = "app-shell"

    const val SHELL_CREATE_ALWAYS = "always"
    const val SHELL_CREATE_NO_SHELL_WITH_NAME = "no-shell-with-name"

    /** What a new session does to the screen: the four values the official `session_action` takes, 0 to 3. */
    const val SESSION_ACTION_SWITCH_AND_OPEN = 0
    const val SESSION_ACTION_KEEP_AND_OPEN = 1
    const val SESSION_ACTION_SWITCH_AND_STAY = 2
    const val SESSION_ACTION_KEEP_AND_STAY = 3
}

/** Where an execute request runs: a new terminal session, or a background process whose output is sent back. */
internal enum class TermuxRunner { TERMINAL_SESSION, APP_SHELL }

/** Whether a request opens a shell every time or only when no shell of that name is running. */
internal enum class TermuxShellCreateMode { ALWAYS, NO_SHELL_WITH_NAME }

/**
 * Where a request wants its result written as files, beside the PendingIntent: the official
 * `result_*` extras. [directory] is a path as the environment sees it.
 */
internal data class TermuxResultFiles(
    val directory: String,
    val singleFile: Boolean,
    val basename: String?,
    val outputFormat: String?,
    val errorFormat: String?,
    val suffix: String?,
)

/**
 * One execute request, read from the intent. [executable] is the path the data URI named, null
 * when a terminal session should start the environment's login shell; [workingDirectory] is the
 * guest path the request asked for, null for the home directory.
 */
internal data class TermuxExecuteRequest(
    val executable: String?,
    val arguments: List<String>,
    val workingDirectory: String?,
    val runner: TermuxRunner,
    /** The text the program reads on its standard input, for a background command. */
    val stdin: String? = null,
    /** The label the service names this command by in logs and error messages. */
    val commandLabel: String = DEFAULT_COMMAND_LABEL,
    /** The title of a terminal session and the name `no-shell-with-name` looks for; the program's file name when unset. */
    val shellName: String? = null,
    val shellCreateMode: TermuxShellCreateMode = TermuxShellCreateMode.ALWAYS,
    /** One of the four `SESSION_ACTION_*` values; anything else the request carried is the first. */
    val sessionAction: Int = TermuxServiceActions.SESSION_ACTION_SWITCH_AND_OPEN,
    val commandDescription: String? = null,
    val commandHelp: String? = null,
    val pluginApiHelp: String? = null,
    /** Whether a background command's output lines go to the log: the official `background_custom_log_level`. */
    val logLevel: Int? = null,
    val resultFiles: TermuxResultFiles? = null,
)

internal const val DEFAULT_COMMAND_LABEL = "Execution Intent Command"

/** The raw extras of an execute intent, before any of them is checked. */
internal data class TermuxExecuteInput(
    val dataPath: String?,
    val arguments: List<String>?,
    val workingDirectory: String?,
    val background: Boolean,
    val runnerName: String?,
    val stdin: String? = null,
    val commandLabel: String? = null,
    val shellName: String? = null,
    val shellCreateMode: String? = null,
    val sessionAction: String? = null,
    val commandDescription: String? = null,
    val commandHelp: String? = null,
    val pluginApiHelp: String? = null,
    val logLevel: String? = null,
    val resultDirectory: String? = null,
    val resultSingleFile: Boolean = false,
    val resultFileBasename: String? = null,
    val resultFileOutputFormat: String? = null,
    val resultFileErrorFormat: String? = null,
    val resultFilesSuffix: String? = null,
)

/**
 * The outcome of reading an execute intent: a request to run, or the reason it was refused.
 * [Refused.reportable] is false for a refusal the official service gives before it has read the
 * caller's PendingIntent, so nothing goes back to the caller for it either.
 */
internal sealed interface TermuxExecuteParse {
    data class Accepted(val request: TermuxExecuteRequest) : TermuxExecuteParse
    data class Refused(val reason: String, val reportable: Boolean = true) : TermuxExecuteParse
}

/** An extra the way the official service reads it: empty is the same as absent. */
internal fun String?.orNullIfEmpty(): String? = takeUnless { it.isNullOrEmpty() }

/** The file name part of [path], the name a shell gets when the request names none. */
internal fun executableBasename(path: String): String = path.trimEnd('/').substringAfterLast('/')

/**
 * Reads the parts of an execute intent in the official service's order. A background request
 * without a runner runs as an app shell, as the official service does; a foreground one opens a
 * terminal session. The runner must be one of the two the service knows and the shell create
 * mode one of its two; a working directory must be absolute so it names one place. Anything
 * else refused here never starts a process.
 */
internal fun parseTermuxExecute(input: TermuxExecuteInput): TermuxExecuteParse {
    val runnerName = input.runnerName.orNullIfEmpty()
        ?: if (input.background) TermuxServiceActions.RUNNER_APP_SHELL else TermuxServiceActions.RUNNER_TERMINAL_SESSION
    val runner = when (runnerName) {
        TermuxServiceActions.RUNNER_TERMINAL_SESSION -> TermuxRunner.TERMINAL_SESSION
        TermuxServiceActions.RUNNER_APP_SHELL -> TermuxRunner.APP_SHELL
        else -> return TermuxExecuteParse.Refused(
            "Invalid execution command runner to TermuxService: `$runnerName`",
            reportable = false,
        )
    }
    val executable = input.dataPath.orNullIfEmpty()
    if (executable != null && !executable.startsWith("/")) {
        return TermuxExecuteParse.Refused("The executable path \"$executable\" is not absolute.")
    }
    val workingDirectory = input.workingDirectory.orNullIfEmpty()
    if (workingDirectory != null && !workingDirectory.startsWith("/")) {
        return TermuxExecuteParse.Refused("The working directory \"$workingDirectory\" is not absolute.")
    }
    val shellName = input.shellName.orNullIfEmpty() ?: executable?.let(::executableBasename)
    val modeName = input.shellCreateMode.orNullIfEmpty() ?: TermuxServiceActions.SHELL_CREATE_ALWAYS
    val mode = when (modeName) {
        TermuxServiceActions.SHELL_CREATE_ALWAYS -> TermuxShellCreateMode.ALWAYS
        TermuxServiceActions.SHELL_CREATE_NO_SHELL_WITH_NAME -> {
            if (shellName.isNullOrEmpty()) {
                return TermuxExecuteParse.Refused("Shell name not set but `$modeName` shell create mode passed")
            }
            TermuxShellCreateMode.NO_SHELL_WITH_NAME
        }
        else -> return TermuxExecuteParse.Refused(
            "Unsupported execution command shell create mode to TermuxService: `$modeName`",
        )
    }
    val sessionAction = input.sessionAction?.toIntOrNull()
        ?.takeIf { it in TermuxServiceActions.SESSION_ACTION_SWITCH_AND_OPEN..TermuxServiceActions.SESSION_ACTION_KEEP_AND_STAY }
        ?: TermuxServiceActions.SESSION_ACTION_SWITCH_AND_OPEN
    val resultDirectory = input.resultDirectory.orNullIfEmpty()
    return TermuxExecuteParse.Accepted(
        TermuxExecuteRequest(
            executable = executable,
            arguments = input.arguments.orEmpty(),
            workingDirectory = workingDirectory,
            runner = runner,
            // The official service hands stdin to app shells only.
            stdin = if (runner == TermuxRunner.APP_SHELL) input.stdin.orNullIfEmpty() else null,
            commandLabel = input.commandLabel.orNullIfEmpty() ?: DEFAULT_COMMAND_LABEL,
            shellName = shellName,
            shellCreateMode = mode,
            sessionAction = sessionAction,
            commandDescription = input.commandDescription.orNullIfEmpty(),
            commandHelp = input.commandHelp.orNullIfEmpty(),
            pluginApiHelp = input.pluginApiHelp.orNullIfEmpty(),
            logLevel = input.logLevel.orNullIfEmpty()?.toIntOrNull(),
            resultFiles = resultDirectory?.let {
                TermuxResultFiles(
                    directory = it,
                    singleFile = input.resultSingleFile,
                    basename = input.resultFileBasename.orNullIfEmpty(),
                    outputFormat = input.resultFileOutputFormat.orNullIfEmpty(),
                    errorFormat = input.resultFileErrorFormat.orNullIfEmpty(),
                    suffix = input.resultFilesSuffix.orNullIfEmpty(),
                )
            },
        ),
    )
}
