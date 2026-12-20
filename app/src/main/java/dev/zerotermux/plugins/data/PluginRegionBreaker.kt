package dev.zerotermux.plugins.data

import android.util.Log
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.region.RegionSuspension
import dev.zerotermux.plugins.region.SuspensionCause
import dev.zerotermux.plugins.region.skipReason
import dev.zerotermux.plugins.runs.HookFinalStatus
import dev.zerotermux.plugins.runs.HookSkipReason
import dev.zerotermux.plugins.runs.HookSource
import dev.zerotermux.plugins.runs.HookTraceFinal
import dev.zerotermux.plugins.runs.HookTraceLink
import dev.zerotermux.plugins.runs.HookTraceOutcome
import dev.zerotermux.plugins.runs.PluginHookTrace
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * The breaker of protocol 3, section 5.10: a plugin that fails, times out or crashes [CONSECUTIVE_LIMIT]
 * times in a row, or [WINDOW_LIMIT] times within [WINDOW_MS], in one region is held back in
 * that region only, so a misbehaving hook cannot slow every call down. Skipped links are not
 * observed at all, and an answer of any other kind ends a run of consecutive failures.
 *
 * Only the suspensions persist ([file]); the counts restart with the process, because a
 * failure window of ten minutes says nothing about the next launch. A suspension stays until
 * the person resumes it ([resume]) or the plugin is uninstalled ([forget]).
 *
 * Suspending and resuming each write a trace to [traces] (origin `host`, invocation
 * `breaker-...`) so the call log shows when and why a plugin dropped out of a region.
 */
internal class PluginRegionBreaker(
    private val file: File? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val traces: (PluginHookTrace) -> Unit = {},
    private val log: (message: String, error: Throwable) -> Unit = { message, error -> Log.w(TAG, message, error) },
) {
    private val lock = Any()
    private val counts = HashMap<Pair<String, RegionId>, Counts>()
    private val held = LinkedHashMap<Pair<String, RegionId>, RegionSuspension>()
    private val state = MutableStateFlow<List<RegionSuspension>>(emptyList())

    /** Every suspension, oldest first; the detail page filters it by plugin. */
    val suspensions: StateFlow<List<RegionSuspension>> get() = state

    init {
        load().forEach { held[it.pluginId to it.region] = it }
        state.value = held.values.toList()
    }

    fun isSuspended(pluginId: String, region: RegionId): Boolean =
        synchronized(lock) { (pluginId to region) in held }

    fun suspensionsOf(pluginId: String): List<RegionSuspension> = state.value.filter { it.pluginId == pluginId }

    /** Why [pluginId] is held back in [region], or null when it is not; chains name the skip by it. */
    fun suspensionOf(pluginId: String, region: RegionId): RegionSuspension? =
        synchronized(lock) { held[pluginId to region] }

    /**
     * The person holds [pluginId] back in [region] (the overview's pause); false when it
     * already was held, by the breaker or an earlier pause. It ends only through [resume].
     */
    fun pause(pluginId: String, region: RegionId): Boolean {
        val key = pluginId to region
        val paused = synchronized(lock) {
            if (key in held) return false
            counts.remove(key)
            RegionSuspension(pluginId, region, SuspensionCause.Person, clock()).also {
                held[key] = it
                publish()
            }
        }
        traces(suspendedTrace(paused))
        return true
    }

    /**
     * Counts one finished link. Only [HookTraceOutcome.Failed] and [HookTraceOutcome.Timeout]
     * are held against it; [HookTraceOutcome.Skipped] is ignored and anything else ends the
     * run of consecutive failures. [crashed] marks a failure that was the plugin's process
     * ending, which the page names apart from an error the plugin reported itself.
     */
    fun observe(pluginId: String, region: RegionId, outcome: HookTraceOutcome, crashed: Boolean = false) {
        if (outcome == HookTraceOutcome.Skipped) return
        val key = pluginId to region
        val tripped = synchronized(lock) {
            if (key in held) return
            val count = counts.getOrPut(key) { Counts() }
            val fault = when {
                outcome == HookTraceOutcome.Timeout -> SuspensionCause.Timeout
                outcome == HookTraceOutcome.Failed && crashed -> SuspensionCause.Crash
                outcome == HookTraceOutcome.Failed -> SuspensionCause.Failure
                else -> {
                    count.run.clear()
                    return
                }
            }
            val now = clock()
            count.run.add(fault)
            count.window.removeAll { now - it.first >= WINDOW_MS }
            count.window.add(now to fault)
            val cause = when {
                count.run.size >= CONSECUTIVE_LIMIT -> dominant(count.run.takeLast(CONSECUTIVE_LIMIT))
                count.window.size >= WINDOW_LIMIT -> dominant(count.window.map { it.second })
                else -> return
            }
            counts.remove(key)
            RegionSuspension(pluginId, region, cause, now).also {
                held[key] = it
                publish()
            }
        }
        traces(suspendedTrace(tripped))
    }

    /** Lifts the suspension and starts counting afresh; false when there was none. */
    fun resume(pluginId: String, region: RegionId): Boolean {
        val key = pluginId to region
        synchronized(lock) {
            if (held.remove(key) == null) return false
            counts.remove(key)
            publish()
        }
        traces(resumedTrace(pluginId, region))
        return true
    }

    /**
     * Forgets what is known of an uninstalled plugin. Not derived from the plugin list: before a
     * new process's first scan that list is empty, and reading it as "nothing installed" would
     * silently lift every persisted suspension at each launch.
     */
    fun forget(pluginId: String) {
        synchronized(lock) {
            counts.keys.removeAll { it.first == pluginId }
            if (held.keys.removeAll { it.first == pluginId }) publish()
        }
    }

    // Called under the lock so saves land in the order the changes were made.
    private fun publish() {
        state.value = held.values.toList()
        save()
    }

    private fun load(): List<RegionSuspension> {
        val source = file ?: return emptyList()
        if (!source.exists()) return emptyList()
        return try {
            val array = JSONObject(source.readText()).getJSONArray("suspended")
            (0 until array.length()).mapNotNull { index ->
                val obj = array.getJSONObject(index)
                val region = RegionId.parse(obj.getString("region")) ?: return@mapNotNull null
                val cause = SuspensionCause.parse(obj.getString("cause")) ?: return@mapNotNull null
                RegionSuspension(obj.getString("plugin"), region, cause, obj.getLong("since"))
            }
        } catch (e: IOException) {
            log("region suspensions unreadable", e)
            emptyList()
        } catch (e: JSONException) {
            log("region suspensions undecodable", e)
            emptyList()
        }
    }

    private fun save() {
        val target = file ?: return
        val array = JSONArray()
        for (entry in held.values) {
            array.put(
                JSONObject().put("plugin", entry.pluginId).put("region", entry.region.toString())
                    .put("cause", entry.cause.wireName).put("since", entry.since),
            )
        }
        try {
            writeFileAtomically(target, JSONObject().put("v", 1).put("suspended", array).toString())
        } catch (e: IOException) {
            log("region suspensions not saved", e)
        }
    }

    private fun suspendedTrace(suspension: RegionSuspension) = hostTrace(
        suspension.region, suspension.since,
        HookTraceLink(
            plugin = suspension.pluginId, source = HookSource.Schema3, form = null, order = null,
            outcome = HookTraceOutcome.Skipped, skipReason = suspension.skipReason,
        ),
        HookTraceFinal(HookFinalStatus.Aborted, reason = "breaker-${suspension.cause.wireName}"),
    )

    private fun resumedTrace(pluginId: String, region: RegionId) = hostTrace(
        region, clock(),
        HookTraceLink(
            plugin = pluginId, source = HookSource.Schema3, form = null, order = null,
            outcome = HookTraceOutcome.Observe,
        ),
        HookTraceFinal(HookFinalStatus.Completed, reason = "breaker-resumed"),
    )

    private fun hostTrace(
        region: RegionId,
        at: Long,
        link: HookTraceLink,
        final: HookTraceFinal,
    ) = PluginHookTrace(
        invocation = "breaker-" + UUID.randomUUID(),
        region = region,
        environmentId = 0L,
        sessionId = null,
        origin = "host",
        startedAt = at,
        durationMs = 0L,
        links = listOf(link),
        final = final,
    )

    private class Counts {
        /** What each failure since the last good answer was, oldest first. */
        val run = ArrayList<SuspensionCause>()

        /** Every failure inside the window, with when it happened. */
        val window = ArrayList<Pair<Long, SuspensionCause>>()
    }

    /**
     * What the page says: the kind most of the failures that tripped the breaker were, and of
     * kinds that are level the one that happened last, so a mixed run is not named after
     * whichever call happened to be the third.
     */
    private fun dominant(faults: List<SuspensionCause>): SuspensionCause {
        val tally = faults.groupingBy { it }.eachCount()
        val most = tally.values.max()
        return faults.last { tally.getValue(it) == most }
    }

    companion object {
        private const val TAG = "RegionBreaker"
        const val CONSECUTIVE_LIMIT = 3
        const val WINDOW_LIMIT = 5
        const val WINDOW_MS = 10 * 60 * 1000L

        /** The file's name under the app's files directory. */
        const val FILE_NAME = "plugin-region-suspensions.json"
    }
}
