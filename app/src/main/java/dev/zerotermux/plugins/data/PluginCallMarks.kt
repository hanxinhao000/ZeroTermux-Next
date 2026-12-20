package dev.zerotermux.plugins.data

import dev.zerotermux.plugins.region.CallMark
import dev.zerotermux.plugins.region.CallMarkKind
import dev.zerotermux.plugins.region.RegionId
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * The newest mark of each region call per subject. A later call of the same subject and
 * region replaces the earlier mark, and one that changed nothing clears it, so a mark always
 * describes what the person sees now rather than something that was undone by the next run.
 * Kept in memory: traces on disk hold the history, and a mark only labels live results.
 */
internal class PluginCallMarks {
    private data class Key(val region: RegionId, val environmentId: Long, val sessionId: Long?)

    private val byKey = ConcurrentHashMap<Key, CallMark>()
    private val all = MutableStateFlow<List<CallMark>>(emptyList())

    /** Every current mark. */
    val marks: StateFlow<List<CallMark>> get() = all

    /**
     * Notes how [result] left [call]. A creation is marked on the environment record it was
     * given, whose id the created environment takes.
     */
    fun record(call: RegionCall, result: RegionCallResult) {
        val subject = call.environment.id
        val mark = when (result) {
            is RegionCallResult.Cancelled -> CallMark(
                call.region, subject, call.sessionId, result.invocation, CallMarkKind.Blocked, listOf(result.by), result.reason,
            )
            is RegionCallResult.Completed -> when {
                result.replacedBy != null -> CallMark(
                    call.region, subject, call.sessionId, result.invocation, CallMarkKind.Provided, listOf(result.replacedBy),
                )
                result.changedBy.isNotEmpty() -> CallMark(
                    call.region, subject, call.sessionId, result.invocation, CallMarkKind.Adjusted, result.changedBy,
                )
                else -> null
            }
        }
        val key = Key(call.region, subject, call.sessionId)
        if (mark == null) byKey.remove(key) else byKey[key] = mark
        all.update { byKey.values.toList() }
    }

    /** The environment is gone: its marks go with it. */
    fun forgetEnvironment(environmentId: Long) {
        byKey.keys.removeAll { it.environmentId == environmentId }
        all.update { byKey.values.toList() }
    }

    /** The session closed: what labeled its opening goes with it. */
    fun forgetSession(sessionId: Long) {
        byKey.keys.removeAll { it.sessionId == sessionId }
        all.update { byKey.values.toList() }
    }
}
