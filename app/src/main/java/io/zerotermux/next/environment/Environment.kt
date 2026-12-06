package io.zerotermux.next.environment

/** IDs below this belong to the built-in examples and Termux; people's own environments start here. */
internal const val FIRST_USER_ENVIRONMENT_ID = 4L

internal enum class RuntimeKind { Avf, PRoot, Termux }
internal enum class EnvironmentStatus { Running, Stopped, Ready, Starting, Failed }
internal enum class Distribution { Debian, Ubuntu, Alpine, Termux }

internal data class LinuxEnvironment(
    val id: Long,
    val distribution: Distribution,
    val runtime: RuntimeKind,
    val storage: String,
    val status: EnvironmentStatus,
    val customName: String? = null,
    /** Epoch millis when the environment last started; set while it runs. */
    val startedAt: Long? = null,
    /** Epoch millis of the last terminal activity in this environment. */
    val lastUsedAt: Long? = null,
) {
    val canRename: Boolean get() = distribution != Distribution.Termux
    /** Termux native is the base every other environment runs on; it can't be exported or removed. */
    val canDelete: Boolean get() = distribution != Distribution.Termux
    val isUserCreated: Boolean get() = id >= FIRST_USER_ENVIRONMENT_ID
}

internal data class TerminalSession(
    val id: Long,
    val environmentId: Long,
    val number: Int,
    val directory: String,
    val lastCommand: String?,
    val lastActiveAt: Long,
    /** A foreground program still running in the session, such as an editor or a server. */
    val runningProgram: String? = null,
)

internal data class EnvironmentSnapshot(
    val environments: List<LinuxEnvironment>,
    val terminals: List<TerminalSession> = emptyList(),
    val showExamples: Boolean = false,
) {
    /** Environment IDs that have at least one open terminal session. */
    val sessions: List<Long> get() = terminals.map { it.environmentId }.distinct()

    fun terminalsOf(environmentId: Long): List<TerminalSession> =
        terminals.filter { it.environmentId == environmentId }.sortedByDescending { it.lastActiveAt }

    /** The most recently used session; the app reopens it on launch. */
    val latest: TerminalSession? get() = terminals.maxByOrNull { it.lastActiveAt }
}
