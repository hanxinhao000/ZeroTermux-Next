package dev.zerotermux.terminal.data

import dev.zerotermux.plugins.data.program.PluginPrograms
import dev.zerotermux.plugins.region.SessionStreamDirection
import dev.zerotermux.terminal.ObservableTransport
import dev.zerotermux.terminal.SessionObserver
import dev.zerotermux.terminal.SessionObserverEnd
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * The `session.output@1` observers (protocol 3, 6.8; P3-6): one [SessionObserver] on the
 * session's fan-out per plugin and live local session its `observe` registration reaches,
 * forwarding the real output to the plugin's program as `stream/chunk` notifications. Each
 * observer has the fan-out's own bounded buffer, so a program that stops reading is cut off
 * alone (`SlowObserverDetached`) and is told `stream/ended` with `overflow`; the end of the
 * session says `ended`, and a link that went away (unregistered, paused, program stopped)
 * `detached`. No history is replayed: the snapshot an observer starts with is dropped.
 */
internal class SessionOutputObservers(private val host: SessionHost, private val scope: CoroutineScope) {

    private data class Key(val pluginId: String, val environmentId: Long, val sessionId: Long)

    private class Watch(val observer: SessionObserver, var job: Job? = null, @Volatile var removed: Boolean = false)

    private val watches = HashMap<Key, Watch>()
    private val sessionsChanged = MutableStateFlow(0L)
    private var programs: PluginPrograms? = null

    /** Starts following [programs]' registrations and the host's sessions. */
    fun start(programs: PluginPrograms) {
        synchronized(this) {
            if (this.programs != null) return
            this.programs = programs
        }
        scope.launch {
            combine(programs.registry.revision, sessionsChanged, programs.streams.sessionPauses, programs.streams.suspensions) { _, _, _, _ -> }
                .collect { reconcile(programs) }
        }
    }

    /** A session process started or stopped. */
    fun refresh() {
        sessionsChanged.value++
    }

    private fun reconcile(programs: PluginPrograms) {
        val wanted = host.liveSessions().flatMap { (sessionId, environmentId) ->
            programs.streams.observers(environmentId, sessionId).map { Key(it, environmentId, sessionId) }
        }.toSet()
        val gone = synchronized(this) { watches.keys - wanted }.mapNotNull { key ->
            synchronized(this) { watches.remove(key) }?.let { key to it }
        }
        for ((key, watch) in gone) {
            watch.removed = true
            watch.observer.close()
            notify(programs, key, "stream/ended", JSONObject().put("reason", "detached"))
        }
        for (key in wanted) {
            if (synchronized(this) { key in watches }) continue
            val transport = host.transport(key.sessionId) as? ObservableTransport ?: continue
            val watch = Watch(transport.attachObserver())
            synchronized(this) { watches[key] = watch }
            watch.job = scope.launch(Dispatchers.IO) { pump(programs, key, watch) }
        }
    }

    private suspend fun pump(programs: PluginPrograms, key: Key, watch: Watch) {
        var seq = 0L
        watch.observer.output.collect { chunk ->
            var offset = 0
            while (offset < chunk.size) {
                val length = minOf(MAX_CHUNK_BYTES, chunk.size - offset)
                val bytes = BASE64.encodeToString(chunk.copyOfRange(offset, offset + length))
                notify(programs, key, "stream/chunk", JSONObject().put("seq", seq++).put("bytes", bytes))
                offset += length
            }
        }
        val removedHere = synchronized(this) {
            if (watches[key] === watch) watches.remove(key)
            watch.removed
        }
        // A watch removed by reconcile already said detached.
        if (removedHere) return
        val reason = when (watch.observer.endReason.value) {
            SessionObserverEnd.Overflowed -> "overflow"
            SessionObserverEnd.SessionEnded -> "ended"
            SessionObserverEnd.Detached, null -> "detached"
        }
        notify(programs, key, "stream/ended", JSONObject().put("reason", reason))
    }

    private fun notify(programs: PluginPrograms, key: Key, method: String, params: JSONObject) {
        params.put("region", SessionStreamDirection.Output.region.toString()).put("session", key.sessionId)
        programs.links.notify(key.pluginId, key.environmentId, method, params)
    }

    private companion object {
        /** Raw bytes per `stream/chunk`; larger reads are split (protocol 3, 6.8). */
        const val MAX_CHUNK_BYTES = 64 * 1024
        val BASE64: Base64.Encoder = Base64.getEncoder()
    }
}
