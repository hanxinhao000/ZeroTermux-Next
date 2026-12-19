package dev.zerotermux.repair

/** A plugin the repair page offers fixes for; the name is already in the person's language. */
internal data class RepairSuspect(
    val id: String,
    val name: String,
    val version: String,
    /** The version a rollback would restore; null when none is kept. */
    val previousVersion: String?,
    val enabled: Boolean,
)

internal enum class RepairRunOutcome { Succeeded, Failed, Cancelled, Interrupted }

/** One plugin script call as the repair page lists it. */
internal data class RepairRun(
    val plugin: String,
    val outcome: RepairRunOutcome,
    val startedAt: Long,
    val error: String?,
)
