package io.zerotermux.next.environment

/** IDs below this belong to the built-in examples and Termux; people's own environments start here. */
internal const val FIRST_USER_ENVIRONMENT_ID = 4L

internal enum class RuntimeKind {
    Avf, PRoot, ChrootNg, Termux;

    /** Runs a distribution's root filesystem; such environments can move between the rootfs runtimes. */
    val rootfs: Boolean get() = this == PRoot || this == ChrootNg
}

/** The runtimes a rootfs environment can use, in the order they are offered. */
internal val ROOTFS_RUNTIMES = listOf(RuntimeKind.PRoot, RuntimeKind.ChrootNg)

/** Whether [runtime] is allowed by a declaration; a missing declaration allows every runtime. */
internal fun Set<RuntimeKind>?.allows(runtime: RuntimeKind): Boolean = this == null || runtime in this

/**
 * Whether chroot-ng can run a given environment on this device. PRoot always can. An unsupported
 * chroot-ng stays listed with its reason, so people learn it exists and why it isn't available.
 */
internal enum class ChrootNgSupport { Supported, DeviceUnsupported, EnvironmentUnsupported }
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
    /** Runtimes its package declared it supports; null means it declared none, so all of them. */
    val declaredRuntimes: Set<RuntimeKind>? = null,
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
