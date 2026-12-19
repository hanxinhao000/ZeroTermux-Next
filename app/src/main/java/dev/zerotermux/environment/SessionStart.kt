package dev.zerotermux.environment

/**
 * How a session's program starts inside its environment, in guest terms: what
 * `session.open@1` links see and may change before the host launches the session.
 */
internal data class SessionStart(
    /** The program, as an absolute guest path or a name the guest's PATH finds, and its arguments. */
    val command: List<String>,
    /** The absolute guest directory the program starts in; null for the home directory. */
    val workingDirectory: String?,
    /** What the host sets in the program's environment on top of the engine's own variables. */
    val variables: Map<String, String>,
) {
    /**
     * Why the host cannot launch this start, or null when it can: an empty command, a
     * relative working directory, or a variable no `execve` environment can carry.
     */
    fun problem(): String? = when {
        command.isEmpty() || command.first().isBlank() -> "the command is empty"
        command.any { '\u0000' in it } -> "the command holds a NUL character"
        workingDirectory != null && !workingDirectory.startsWith("/") -> "the working directory is not an absolute path"
        variables.keys.any { it.isEmpty() || '=' in it || '\u0000' in it } -> "a variable name is empty or holds = or NUL"
        variables.values.any { '\u0000' in it } -> "a variable value holds a NUL character"
        else -> null
    }
}
