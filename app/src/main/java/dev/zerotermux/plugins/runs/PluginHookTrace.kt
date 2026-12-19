package dev.zerotermux.plugins.runs

import dev.zerotermux.plugins.region.RegionId

/**
 * The hook trace of one region call (protocol 3, section 5.9): which plugins took part in
 * the call's chain, in order, what each did, and the changed fields before and after.
 * Written once per call, including calls that only passed through schema 2 hooks, and
 * kept per region by [dev.zerotermux.plugins.data.PluginHookTraces] so a plugin developer
 * can see what their hook changed. Business results point back to [invocation] so the
 * interface can explain a changed or blocked result.
 */
internal data class PluginHookTrace(
    /** The call's id, which results keep to link back to this trace. */
    val invocation: String,
    val region: RegionId,
    val environmentId: Long,
    /** The session the call concerned; null for calls that have none. */
    val sessionId: Long?,
    /** Who started the call, as the protocol names it (for example `person`). */
    val origin: String,
    /** Epoch milliseconds when the call started. */
    val startedAt: Long,
    /** Wall-clock milliseconds the whole call took. */
    val durationMs: Long,
    /** Every participant in chain order, including the ones that were skipped. */
    val links: List<HookTraceLink>,
    val final: HookTraceFinal,
)

/** One participant of a call's chain and what it did. */
internal data class HookTraceLink(
    val plugin: String,
    val source: HookSource,
    /** The form the participant was declared in; null for an older record without one. */
    val form: HookForm?,
    /** `late` when the participant runs after the ordinary chain; null when not recorded. */
    val order: HookOrder?,
    val outcome: HookTraceOutcome,
    /** Time the participant's own code took, excluding the rest of the chain. */
    val ownMs: Long? = null,
    /** Why a [HookTraceOutcome.Skipped] participant did not run. */
    val skipReason: HookSkipReason? = null,
    /** The plugin that replaced this one: set for [HookSkipReason.Superseded]. */
    val by: String? = null,
    /** Set for [HookTraceOutcome.Failed] and [HookTraceOutcome.Timeout]. */
    val failure: HookFailure? = null,
    /** The top-level fields this participant changed; empty when it changed none. */
    val changes: List<HookFieldChange> = emptyList(),
)

/** How a call ended as a whole. */
internal data class HookTraceFinal(
    val status: HookFinalStatus,
    /** The plugin that cancelled or replaced the call. */
    val by: String? = null,
    /** The plugin's stated reason for a cancellation. */
    val reason: String? = null,
    /** The host's failure kind for a [HookFinalStatus.Failed] call. */
    val failureKind: HookFailureKind? = null,
)

/** One changed top-level field: its value before and after the participant ran. */
internal data class HookFieldChange(
    val target: HookChangeTarget,
    val field: String,
    val before: HookValue,
    val after: HookValue,
)

/**
 * An encoded value kept in a trace. [json] is the value's JSON text, cut to
 * [MAX_CHARS] when it was longer; [truncated] says the cut happened.
 */
internal data class HookValue(val json: String, val truncated: Boolean) {
    companion object {
        /** Cap per value, in characters: 4 KiB of encoded JSON, as protocol 3 section 5.9 sets. */
        const val MAX_CHARS = 4 * 1_024

        /** The stored form of [json]: as given when it fits, otherwise cut and flagged. */
        fun bounded(json: String): HookValue =
            if (json.length <= MAX_CHARS) HookValue(json, truncated = false)
            else HookValue(json.take(MAX_CHARS), truncated = true)
    }
}

internal enum class HookSource(val wireName: String) {
    Schema2("schema2"),
    Schema3("schema3"),
    ;

    companion object {
        fun parse(wireName: String): HookSource? = entries.firstOrNull { it.wireName == wireName }
    }
}

internal enum class HookForm(val wireName: String) {
    Program("program"),
    Script("script"),
    Hook("hook"),
    ;

    companion object {
        fun parse(wireName: String): HookForm? = entries.firstOrNull { it.wireName == wireName }
    }
}

internal enum class HookOrder(val wireName: String) {
    Early("early"),
    Normal("normal"),
    Late("late"),
    ;

    companion object {
        fun parse(wireName: String): HookOrder? = entries.firstOrNull { it.wireName == wireName }
    }
}

internal enum class HookTraceOutcome(val wireName: String) {
    Observe("observe"),
    ModifyArgs("modify-args"),
    ModifyResult("modify-result"),
    Replace("replace"),
    Cancel("cancel"),
    Failed("failed"),
    Timeout("timeout"),
    Skipped("skipped"),
    ;

    companion object {
        fun parse(wireName: String): HookTraceOutcome? = entries.firstOrNull { it.wireName == wireName }
    }
}

internal enum class HookSkipReason(val wireName: String) {
    NotReady("not-ready"),
    Unavailable("unavailable"),
    Paused("paused"),
    Background("background"),
    PersonPaused("person-paused"),
    Suspended("suspended"),
    ChainBudget("chain-budget"),
    Superseded("superseded"),
    Undecided("undecided"),
    InsideReplacer("inside-replacer"),
    ;

    companion object {
        fun parse(wireName: String): HookSkipReason? = entries.firstOrNull { it.wireName == wireName }
    }
}

internal enum class HookFailureKind(val wireName: String) {
    InvalidOutput("invalid-output"),
    BeyondRegistration("beyond-registration"),
    Crash("crash"),
    Error("error"),
    ;

    companion object {
        fun parse(wireName: String): HookFailureKind? = entries.firstOrNull { it.wireName == wireName }
    }
}

/** What went wrong with a failed participant: the kind and a short detail for people. */
internal data class HookFailure(val kind: HookFailureKind, val detail: String)

internal enum class HookChangeTarget(val wireName: String) {
    Args("args"),
    Result("result"),
    ;

    companion object {
        fun parse(wireName: String): HookChangeTarget? = entries.firstOrNull { it.wireName == wireName }
    }
}

internal enum class HookFinalStatus(val wireName: String) {
    Completed("completed"),
    Cancelled("cancelled"),
    Failed("failed"),
    Replaced("replaced"),
    Aborted("aborted"),
    ;

    companion object {
        fun parse(wireName: String): HookFinalStatus? = entries.firstOrNull { it.wireName == wireName }
    }
}
