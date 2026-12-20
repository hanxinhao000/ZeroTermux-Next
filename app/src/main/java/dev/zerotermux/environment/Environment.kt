package dev.zerotermux.environment

import dev.zerotermux.R

/** IDs below this belonged to the prototype's built-in examples; people's own environments start here. */
internal const val FIRST_USER_ENVIRONMENT_ID = 4L

internal enum class RuntimeKind {
    Avf, PRoot, ChrootNg, Chroot, Termux,

    /**
     * A runtime a plugin provides through its `runtimes` contribution (doc/plugins.md). It is
     * never `rootfs`: the environment still unpacks a root filesystem, but its lifecycle is
     * driven by the plugin's scripts, which only the data layer may reach for.
     */
    Plugin;

    /** Runs a distribution's root filesystem; such environments can move between the rootfs runtimes. */
    val rootfs: Boolean get() = this == PRoot || this == ChrootNg || this == Chroot

    /**
     * Whether the app can pack such an environment into a backup. AVF keeps its disk inside the
     * VM, and a plugin runtime decides ownership and layout in its own scripts.
     */
    val exportable: Boolean get() = this != Avf && this != Plugin
}

/** Which runtime of which plugin an environment with [RuntimeKind.Plugin] refers to. */
internal data class PluginRuntimeRef(val pluginId: String, val runtimeId: String)

/** The runtimes a rootfs environment can use, in the order they are offered. */
internal val ROOTFS_RUNTIMES = listOf(RuntimeKind.PRoot, RuntimeKind.ChrootNg, RuntimeKind.Chroot)

/**
 * The runtimes a rootfs environment on this runtime can switch to, itself included. chroot runs the
 * guest as real root and its first start gives the files their real owners, which PRoot and
 * chroot-ng, running as the app, can then neither read nor write; so a chroot environment moves
 * back only when [chrootCanLeave] is on (a debug tools switch), the files then handed back to the
 * app through su, and some programs may still not run. PRoot and chroot-ng may always move to
 * chroot, after a confirmation (RuntimeDialog).
 */
internal fun RuntimeKind.switchableRuntimes(chrootCanLeave: Boolean): List<RuntimeKind> = when {
    !rootfs -> emptyList()
    this == RuntimeKind.Chroot && !chrootCanLeave -> listOf(RuntimeKind.Chroot)
    else -> ROOTFS_RUNTIMES
}

/** Whether [runtime] is allowed by a declaration; a missing declaration allows every runtime. */
internal fun Set<RuntimeKind>?.allows(runtime: RuntimeKind): Boolean = this == null || runtime in this

/** Whether the person can pick this runtime now: it runs, or a tap would ask for root or show a manager hint. */
internal val RuntimeSupport.userSelectable: Boolean
    get() = this == RuntimeSupport.Supported ||
        this == RuntimeSupport.Unasked ||
        this == RuntimeSupport.RootRefused ||
        this == RuntimeSupport.RootFailed ||
        this is RuntimeSupport.RootManagerGrantRequired

/**
 * The runtime a new environment starts on: the first declared one this device can actually
 * run; when none can, the first declared one so the choice row still shows its reason.
 */
internal fun defaultRuntime(checks: RuntimeChecks, declared: Set<RuntimeKind>?): RuntimeKind {
    val allowed = ROOTFS_RUNTIMES.filter { declared.allows(it) }
    return allowed.firstOrNull { checks.of(it).userSelectable } ?: allowed.first()
}

/**
 * Whether a runtime can run a given environment on this device. An unsupported runtime stays listed
 * with its reason, so people learn it exists and why it isn't available; starting an environment on
 * it fails with the same reason.
 */
internal sealed interface RuntimeSupport {
    data object Supported : RuntimeSupport
    /** A probe or a root request is still running; the option shows progress, not a verdict. */
    data object Checking : RuntimeSupport
    /** chroot only: su exists but nobody asked for root yet; tapping the option asks. */
    data object Unasked : RuntimeSupport
    /** chroot only: the last root request was denied or timed out; asking again is allowed. */
    data object RootRefused : RuntimeSupport
    /** chroot only: the root request itself errored; asking again is allowed. */
    data object RootFailed : RuntimeSupport
    /** chroot only: no su on PATH, but a known root manager is installed and needs to grant access. */
    data class RootManagerGrantRequired(val managerName: String) : RuntimeSupport
    data object NotRooted : RuntimeSupport
    data object DeviceUnsupported : RuntimeSupport
    data object EnvironmentUnsupported : RuntimeSupport
}

/**
 * The checks of the runtimes that have them; PRoot and Termux have none and always pass here.
 * AVF is not offered any more, so an environment still carrying it reports the device as not
 * supporting the runtime — the existing "device does not support" copy covers it.
 */
internal data class RuntimeChecks(
    val chrootNg: RuntimeSupport = RuntimeSupport.Supported,
    val chroot: RuntimeSupport = RuntimeSupport.Supported,
) {
    fun of(runtime: RuntimeKind): RuntimeSupport = when (runtime) {
        RuntimeKind.ChrootNg -> chrootNg
        RuntimeKind.Chroot -> chroot
        RuntimeKind.Avf -> RuntimeSupport.DeviceUnsupported
        // Plugin runtimes have no device-level gate; availability is the plugin's own state.
        RuntimeKind.PRoot, RuntimeKind.Termux, RuntimeKind.Plugin -> RuntimeSupport.Supported
    }
}
internal enum class EnvironmentStatus { Running, Stopped, Ready, Starting, Failed }

/**
 * The distribution buckets the app has icons and labels for. [Other] covers rootfs packages whose
 * catalog `distribution` is none of the named ones; their real id stays on [LinuxEnvironment.rootfs].
 */
internal enum class Distribution { Debian, Ubuntu, Alpine, Kali, Arch, Fedora, Rocky, OpenSuse, OpenEuler, Void, Termux, Other }

/**
 * Which step of a chroot start an su failure belongs to. The problem report serializes
 * these lowercase; they tell a report reader whether root was refused at the probe, the
 * ownership restore or the session launch.
 */
internal enum class SuStep { Check, Ownership, Launch }

/**
 * How an su call failed, precise enough for the problem report and for the UI to pick
 * its wording: [SpawnFailed] is su never starting (missing file or exec refused for
 * this uid — an ungranted KernelSU uid or the "traditional su" toggle off),
 * [TimedOut] is su still running at the deadline, [ExitedNonZero] is su answering with
 * a nonzero status and its own complaint on the output head, [ExitedZero] is su
 * exiting 0 without the expected result — for the check step that means no `uid=0`
 * line, the KernelSU case where exec was let through without granting root — and
 * [NoExitStatus] is a step that failed before su produced any status at all (a
 * missing script, a refused spawn on a one-shot run).
 */
internal enum class SuFailureKind(val wireName: String) {
    SpawnFailed("spawn_failed"),
    TimedOut("timed_out"),
    ExitedNonZero("exit_nonzero"),
    ExitedZero("exit_zero"),
    NoExitStatus("no_exit"),
}

/**
 * The failure kind of one su invocation from its observable outcome. [spawned] and
 * [timedOut] are only known to the check probe; one-shot runs pass `true`/`false`
 * and land on [SuFailureKind.NoExitStatus] when no exit code came back.
 */
internal fun suFailureKind(spawned: Boolean, timedOut: Boolean, exitCode: Int?): SuFailureKind = when {
    !spawned -> SuFailureKind.SpawnFailed
    timedOut -> SuFailureKind.TimedOut
    exitCode == null -> SuFailureKind.NoExitStatus
    exitCode != 0 -> SuFailureKind.ExitedNonZero
    else -> SuFailureKind.ExitedZero
}

/**
 * What one su invocation showed, kept for the problem report: which step asked for it,
 * the su path that was resolved, its exit code and the head of its output. [suPath],
 * [exitCode] and [output] stay null for failures that never reached a running su — a
 * missing script file or a refused spawn has nothing to report from su itself.
 */
internal data class SuDiagnostics(
    val step: SuStep,
    val kind: SuFailureKind,
    val suPath: String?,
    val exitCode: Int?,
    val output: String?,
)

/**
 * The head of one su run's output for the problem report: at most [maxLines] lines and
 * [maxChars] characters — enough to show a refusal or a missing command without letting
 * a chatty shell grow the report. Null when there is nothing worth sending.
 */
internal fun suOutputHead(text: String?, maxLines: Int = 5, maxChars: Int = 2048): String? {
    val head = text?.lineSequence()?.take(maxLines)?.joinToString("\n")?.take(maxChars)
    return head?.ifEmpty { null }
}

/**
 * Why an environment's last start or install failed; null while it is healthy or running.
 * [RuntimeCheck] is a runtime probe refusing the start; [Install] is downloading or unpacking
 * the environment's own files.
 */
internal sealed interface EnvironmentFailure {
    data class RuntimeCheck(val support: RuntimeSupport, val su: SuDiagnostics? = null) : EnvironmentFailure
    enum class Install : EnvironmentFailure { NoNetwork, Download, Verify, Space, Files, AppUpdateRequired }

    /** The plugin providing this environment's runtime is disabled or uninstalled. */
    data object PluginUnavailable : EnvironmentFailure

    /** A `runtime.*` script call failed; [message] is the script's own error when it gave one. */
    data class PluginScript(val message: String?) : EnvironmentFailure

    /** The app could not write the environment's own state files, so the start was refused. */
    data object Storage : EnvironmentFailure

    /**
     * A plugin's `environment.start` link cancelled the start. [pluginName] is what the
     * person sees ("blocked by the plugin X"); [reason] is the plugin's own words, when it
     * gave a usable one.
     */
    data class BlockedByPlugin(val pluginId: String, val pluginName: String, val reason: String?) : EnvironmentFailure

    /** The environment's files could not be deleted; [detail] says what stopped the delete. */
    enum class Delete : EnvironmentFailure { Sessions, Mounts, Files }
}

/** How a create request that went through the `environment.create` chain came out. */
internal sealed interface EnvironmentCreation {
    data class Created(val id: Long) : EnvironmentCreation

    /** A plugin's link cancelled the creation; nothing was added. */
    data class Blocked(val pluginId: String, val pluginName: String, val reason: String?) : EnvironmentCreation
}

/** The distribution's name as a string resource; non-Compose readers such as the documents provider resolve it with Context.getString. */
internal val Distribution.label: Int
    get() = when (this) {
        Distribution.Debian -> R.string.distro_debian
        Distribution.Ubuntu -> R.string.distro_ubuntu
        Distribution.Alpine -> R.string.distro_alpine
        Distribution.Kali -> R.string.distro_kali
        Distribution.Arch -> R.string.distro_arch
        Distribution.Fedora -> R.string.distro_fedora
        Distribution.Rocky -> R.string.distro_rocky
        Distribution.OpenSuse -> R.string.distro_opensuse
        Distribution.OpenEuler -> R.string.distro_openeuler
        Distribution.Void -> R.string.distro_void
        Distribution.Termux -> R.string.native_environment
        Distribution.Other -> R.string.distro_other
    }

internal data class LinuxEnvironment(
    val id: Long,
    val distribution: Distribution,
    val runtime: RuntimeKind,
    /** Measured directory size in bytes, or null until the first storage scan finishes. */
    val storageBytes: Long? = null,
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
    /** The catalog entry this environment downloads and unpacks; null for imported and Termux ones. */
    val rootfs: RootfsSource? = null,
    /** For [RuntimeKind.Plugin] environments, the plugin runtime they run on; null otherwise. */
    val pluginRuntime: PluginRuntimeRef? = null,
    /**
     * The guest's os-release identity (`ID`, `ID_LIKE`, `VERSION_ID`), read when the
     * environment's files finish installing; Termux reports the fixed [OsReleaseInfo.TERMUX].
     * Null until the backend fills it in once; afterwards it stays [OsReleaseInfo.EMPTY] when
     * no os-release could be read.
     */
    val osRelease: OsReleaseInfo? = null,
    /** Why the last start or install failed; null for any other failure. */
    val failure: EnvironmentFailure? = null,
    /**
     * For an environment with a file install — a catalog rootfs or the Termux bootstrap —
     * where that install stands, including a failure or interruption the last process
     * recorded on disk. Null for environments without one: [status] and
     * [failure] already carry everything the card needs for those. Derived by the
     * backend, never persisted.
     */
    val install: RootfsInstall? = null,
    /** What the runtime measured while the environment runs; null when nothing real was sampled. */
    val activity: EnvironmentActivity? = null,
) {
    /** Every environment can be renamed; the details page asks for the new name first. */
    val canRename: Boolean get() = true
    /** Every environment can be deleted, Termux included: its prefix goes like any other files. */
    val canDelete: Boolean get() = true
    val isUserCreated: Boolean get() = id >= FIRST_USER_ENVIRONMENT_ID
}

/**
 * Live readings of a running environment, sampled from the processes behind its sessions.
 * [cpuPercent] is in percent of one core (a fully busy core reads 100); [cpuTrend] holds the
 * recent fractions of one core, oldest first, for the sparkline.
 */
internal data class EnvironmentActivity(
    val memoryBytes: Long,
    val memoryTotalBytes: Long,
    val cpuPercent: Float,
    val cpuTrend: List<Float>,
)

internal data class TerminalSession(
    val id: Long,
    val environmentId: Long,
    val number: Int,
    val directory: String,
    val lastCommand: String?,
    val lastActiveAt: Long,
    /** A foreground program still running in the session, such as an editor or a server. */
    val runningProgram: String? = null,
    /** A label the session was opened with — a plugin run's contribution title; null for plain sessions. */
    val title: String? = null,
    /** The exit status the session's process reported; null while it runs. */
    val exitCode: Int? = null,
    /**
     * The guest directory a Termux session starts in, when it was opened from a running one
     * (official termux-app starts it where the current shell works); null for the default.
     */
    val workingDirectory: String? = null,
)

internal data class EnvironmentSnapshot(
    val environments: List<LinuxEnvironment>,
    val terminals: List<TerminalSession> = emptyList(),
    /**
     * Set when the saved environment records could not be read; writes are frozen and the
     * page says so instead of showing an empty list. Null while records load fine.
     */
    val recordsFailure: EnvironmentRecordsFailure? = null,
) {
    /** Environment IDs that have at least one open terminal session. */
    val sessions: List<Long> get() = terminals.map { it.environmentId }.distinct()

    fun terminalsOf(environmentId: Long): List<TerminalSession> =
        terminals.filter { it.environmentId == environmentId }.sortedByDescending { it.lastActiveAt }

    /** The most recently used session; the app reopens it on launch. */
    val latest: TerminalSession? get() = terminals.maxByOrNull { it.lastActiveAt }
}

/** Why the saved user-environment list could not be read; the page picks copy per kind. */
internal enum class EnvironmentRecordsFailure { Unreadable }

private const val KIB = 1024L
private const val MIB = 1024L * KIB
private const val GIB = 1024L * MIB

/**
 * Storage sizes as people read them: "12.4 GB", "820 MB", "96 KB". One decimal for GB keeps
 * large rootfs sizes honest without pretending to byte precision; smaller units stay whole.
 */
internal fun formatBytes(bytes: Long): String {
    val value = bytes.coerceAtLeast(0)
    return when {
        value >= GIB -> "${"%.1f".format(java.util.Locale.US, value / GIB.toDouble())} GB"
        value >= MIB -> "${value / MIB} MB"
        value >= KIB -> "${value / KIB} KB"
        else -> "0 KB"
    }
}

/** The result of exporting one environment; the id tells which environment it was for. */
internal data class ManifestExport(val environmentId: Long, val outcome: Outcome) {
    /**
     * Cancelled is the person's own doing: the export ends without a result to report.
     * InvalidTarget means the picked destination sits inside the environment's own
     * storage, where the backup would feed back into the pack it is written to.
     * Unsupported means the environment itself cannot be packed — leftover mounts, no
     * tar inside, no su — so no destination would have helped.
     */
    enum class Outcome { Exported, PackFailed, WriteFailed, Cancelled, InvalidTarget, Unsupported }
}
