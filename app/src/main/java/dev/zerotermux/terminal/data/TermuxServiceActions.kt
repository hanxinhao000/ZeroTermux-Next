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
    const val EXTRA_LABEL = "dev.zerotermux.execute.command_label"

    /** Key of the result bundle a background command sends back through its PendingIntent. */
    const val RESULT_EXTRA = "result"

    const val RUNNER_TERMINAL_SESSION = "terminal-session"
    const val RUNNER_APP_SHELL = "app-shell"
}

/** Where an execute request runs: a new terminal session, or a background process whose output is sent back. */
internal enum class TermuxRunner { TERMINAL_SESSION, APP_SHELL }

/**
 * One execute request, read from the intent. [executable] is the host path the data URI named;
 * [workingDirectory] is the guest path the request asked for, null for the home directory.
 */
internal data class TermuxExecuteRequest(
    val executable: String,
    val arguments: List<String>,
    val workingDirectory: String?,
    val runner: TermuxRunner,
    /** The text the program reads on its standard input, for a background command. */
    val stdin: String? = null,
    /** The title of the terminal session the program opens in; null for the default title. */
    val label: String? = null,
)

/** The outcome of reading an execute intent: a request to run, or the reason it was refused. */
internal sealed interface TermuxExecuteParse {
    data class Accepted(val request: TermuxExecuteRequest) : TermuxExecuteParse
    data class Refused(val reason: String) : TermuxExecuteParse
}

/**
 * Reads the parts of an execute intent. A background request without a runner runs as an app
 * shell, as the official service does; a foreground one opens a terminal session. The
 * executable must be an absolute path, the working directory too when given, and the runner
 * name one of the two the service knows: anything else is refused before a process starts.
 */
internal fun parseTermuxExecute(
    dataPath: String?,
    arguments: List<String>?,
    workingDirectory: String?,
    background: Boolean,
    runnerName: String?,
    stdin: String? = null,
    label: String? = null,
): TermuxExecuteParse {
    if (dataPath.isNullOrBlank()) return TermuxExecuteParse.Refused("no executable was given")
    if (!dataPath.startsWith("/")) return TermuxExecuteParse.Refused("the executable path is not absolute")
    if (workingDirectory != null && !workingDirectory.startsWith("/")) {
        return TermuxExecuteParse.Refused("the working directory is not absolute")
    }
    val runner = when (runnerName) {
        null -> if (background) TermuxRunner.APP_SHELL else TermuxRunner.TERMINAL_SESSION
        TermuxServiceActions.RUNNER_TERMINAL_SESSION -> TermuxRunner.TERMINAL_SESSION
        TermuxServiceActions.RUNNER_APP_SHELL -> TermuxRunner.APP_SHELL
        else -> return TermuxExecuteParse.Refused("the runner is not one the service knows")
    }
    return TermuxExecuteParse.Accepted(
        TermuxExecuteRequest(dataPath, arguments.orEmpty(), workingDirectory, runner, stdin, label),
    )
}
