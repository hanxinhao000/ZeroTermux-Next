package dev.zerotermux.plugins

import dev.zerotermux.plugins.region.RegionId

/** One program instance: a plugin's program in one environment. */
internal data class ProgramKey(val pluginId: String, val environmentId: Long)

/** Why an instance cannot be started right now; the detail page words each one. */
internal enum class ProgramUnavailableReason {
    Disabled,
    NotApplicable,
    EnvironmentUnsupported,
    Exporting,
    MissingCommand,
    RepairMode,

    /** The app is in the background and the plugin did not declare `background`. */
    Background,
}

/** Where an instance stands (protocol 3 spec 3.3). */
internal sealed interface ProgramState {
    data object Stopped : ProgramState
    data object Starting : ProgramState
    data object Running : ProgramState
    data object Stopping : ProgramState

    /** Crashed; the next start happens at [restartAtMs] (epoch milliseconds). */
    data class Backoff(val restartAtMs: Long) : ProgramState

    /** Crashed three times within the window; only a person's restart or a plugin change resumes it. */
    data object Paused : ProgramState

    data class Unavailable(val reason: ProgramUnavailableReason) : ProgramState
}

/** What made the host start a program; sent in `initialize` and kept in the run record. */
internal sealed interface ProgramStartReason {
    val wireKind: String

    data object EnvironmentStarted : ProgramStartReason {
        override val wireKind = "environment.started"
    }

    data class Region(val region: RegionId) : ProgramStartReason {
        override val wireKind = "region"
    }

    /** A contribution the program supplies was called. */
    data object Call : ProgramStartReason {
        override val wireKind = "call"
    }

    /** Another plugin called one of this plugin's exports. */
    data object Export : ProgramStartReason {
        override val wireKind = "export"
    }

    /** After a crash or a person's restart. */
    data object Restart : ProgramStartReason {
        override val wireKind = "restart"
    }
}

/** How a run of a program ended. */
internal enum class ProgramEnd {
    /** The host shut it down on request (plugin changed, environment stopping, export). */
    Stopped,
    Idle,
    Background,

    /** The process exited without being told to. */
    Exited,
    HandshakeFailed,
    LaunchFailed,

    /** Too many unreadable lines. */
    ProtocolError,

    /** Consecutive host requests went unanswered. */
    Hung,
    ;

    val isCrash: Boolean get() = this == Exited || this == HandshakeFailed || this == LaunchFailed ||
        this == ProtocolError || this == Hung
}

/** One run of an instance, for the run log. */
internal data class ProgramRun(
    val key: ProgramKey,
    val reason: ProgramStartReason,
    val startedAt: Long,
    /** Process start to `initialize` answered, or null when the handshake never finished. */
    val handshakeMs: Long?,
    val end: ProgramEnd,
    val exitCode: Int?,
    /** The last 64 KB of standard error. */
    val stderrTail: String,
)

/** A plugin's program as the conditions source describes it. */
internal data class ProgramSpec(
    val pluginId: String,
    /** Declares `background`: may run while the app is in the background. */
    val background: Boolean,
    val activations: List<ProgramActivation>,
)

internal sealed interface ProgramActivation {
    data object EnvironmentStarted : ProgramActivation
    data class Region(val region: RegionId) : ProgramActivation
}

/**
 * The numbers protocol 3 leaves configurable (spec 2.8, 3.4 to 3.6, 2.10), in one place so
 * tests shrink them and measured values change them without touching the logic.
 */
internal data class ProgramLimits(
    val handshakeTimeoutMs: Long = 10_000,
    val shutdownTimeoutMs: Long = 5_000,
    val exitGraceMs: Long = 2_000,
    val idleStopMs: Long = 300_000,
    val backgroundGraceMs: Long = 60_000,
    val backoffMs: List<Long> = listOf(1_000, 5_000, 30_000),
    val crashWindowMs: Long = 300_000,
    val maxCrashesInWindow: Int = 3,
    /** A run this long clears the consecutive crash count. */
    val stableRunMs: Long = 300_000,
    val violationWindowMs: Long = 60_000,
    val maxViolations: Int = 16,
    val maxConsecutiveTimeouts: Int = 3,
)
