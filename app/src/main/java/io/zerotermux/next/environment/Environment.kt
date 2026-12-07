package io.zerotermux.next.environment

import io.zerotermux.next.R

/** IDs below this belong to the built-in examples and Termux; people's own environments start here. */
internal const val FIRST_USER_ENVIRONMENT_ID = 4L

internal enum class RuntimeKind {
    Avf, PRoot, ChrootNg, Chroot, Termux;

    /** Runs a distribution's root filesystem; such environments can move between the rootfs runtimes. */
    val rootfs: Boolean get() = this == PRoot || this == ChrootNg || this == Chroot
}

/** The runtimes a rootfs environment can use, in the order they are offered. */
internal val ROOTFS_RUNTIMES = listOf(RuntimeKind.PRoot, RuntimeKind.ChrootNg, RuntimeKind.Chroot)

/** Whether [runtime] is allowed by a declaration; a missing declaration allows every runtime. */
internal fun Set<RuntimeKind>?.allows(runtime: RuntimeKind): Boolean = this == null || runtime in this

/**
 * Whether a runtime can run a given environment on this device. An unsupported runtime stays listed
 * with its reason, so people learn it exists and why it isn't available; starting an environment on
 * it fails with the same reason.
 */
internal enum class RuntimeSupport { Supported, NotRooted, DeviceUnsupported, EnvironmentUnsupported }

/** The checks of the runtimes that have them; PRoot, AVF and Termux have none and always pass here. */
internal data class RuntimeChecks(
    val chrootNg: RuntimeSupport = RuntimeSupport.Supported,
    val chroot: RuntimeSupport = RuntimeSupport.Supported,
) {
    fun of(runtime: RuntimeKind): RuntimeSupport = when (runtime) {
        RuntimeKind.ChrootNg -> chrootNg
        RuntimeKind.Chroot -> chroot
        RuntimeKind.Avf, RuntimeKind.PRoot, RuntimeKind.Termux -> RuntimeSupport.Supported
    }
}
internal enum class EnvironmentStatus { Running, Stopped, Ready, Starting, Failed }

/**
 * The distribution buckets the app has icons and labels for. [Other] covers rootfs packages whose
 * catalog `distribution` is none of the named ones; their real id stays on [LinuxEnvironment.rootfs].
 */
internal enum class Distribution { Debian, Ubuntu, Alpine, Termux, Other }

/**
 * Why an environment's last start or install failed; null while it is healthy or running.
 * [RuntimeCheck] is a runtime probe refusing the start; [Install] is downloading or unpacking
 * the environment's own files (today only the Termux bootstrap does this).
 */
internal sealed interface EnvironmentFailure {
    data class RuntimeCheck(val support: RuntimeSupport) : EnvironmentFailure
    enum class Install : EnvironmentFailure { NoNetwork, Download, Verify, Space, Files }
}

/** The distribution's name as a string resource; non-Compose readers such as the documents provider resolve it with Context.getString. */
internal val Distribution.label: Int
    get() = when (this) {
        Distribution.Debian -> R.string.distro_debian
        Distribution.Ubuntu -> R.string.distro_ubuntu
        Distribution.Alpine -> R.string.distro_alpine
        Distribution.Termux -> R.string.native_environment
        Distribution.Other -> R.string.distro_other
    }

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
    /** The runtime profile it refers to; null uses its runtime's default profile. */
    val profileId: String? = null,
    /** The catalog entry this environment downloads and unpacks; null for imported and example ones. */
    val rootfs: RootfsSource? = null,
    /** Why the last start or install failed; null for any other failure. */
    val failure: EnvironmentFailure? = null,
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
