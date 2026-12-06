package io.zerotermux.next.ai

/**
 * Whether a command only reads, for the "run read-only commands" setting. It is decided here, from
 * the command itself, and never taken from the AI's answer: a model that called every command
 * read-only would otherwise get past the confirmation. Anything not clearly read-only counts as a
 * change and waits for the person.
 */
internal fun isReadOnlyCommand(command: String): Boolean {
    val text = command.trim()
    // Pipes, chaining, redirection, substitution and background jobs can each hide a change.
    if (text.isEmpty() || text.any { it in UNSAFE_CHARACTERS }) return false
    val words = text.split(WHITESPACE)
    val name = words.first()
    val args = words.drop(1)
    // A leading VAR=value changes the environment of whatever follows.
    if ('=' in name) return false
    if (args == listOf("--version") || args == listOf("--help")) return true
    return when (name) {
        in READ_ONLY_TOOLS -> true
        "command" -> args.firstOrNull() == "-v"
        "git" -> args.firstOrNull() in READ_ONLY_GIT
        "find" -> args.none { it in FIND_ACTIONS }
        else -> false
    }
}

private const val UNSAFE_CHARACTERS = "|;&><`$\n"
private val WHITESPACE = Regex("\\s+")

/** Tools that only print what they find, whatever their options. */
private val READ_ONLY_TOOLS = setOf(
    "ls", "pwd", "cat", "head", "tail", "wc", "grep", "df", "du", "free", "uptime", "uname", "whoami", "id",
    "hostname", "date", "which", "type", "stat", "file", "echo", "ps", "lsblk", "lscpu", "nproc", "realpath",
    "basename", "dirname", "printenv",
)

private val READ_ONLY_GIT = setOf("status", "log", "diff", "show")

/** find options that delete files or run other commands. */
private val FIND_ACTIONS = setOf("-delete", "-exec", "-execdir", "-ok", "-okdir", "-fprint", "-fprintf", "-fls")
