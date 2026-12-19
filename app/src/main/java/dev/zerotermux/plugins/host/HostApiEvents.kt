package dev.zerotermux.plugins.host

/** The first group of subscribable events; each needs the capability that reads the same data. */
internal enum class HostApiEvent(val wireName: String, val capability: HostApiCapability) {
    EnvironmentState("environment.state", HostApiCapability.ReadEnvironments),
    SessionList("session.list", HostApiCapability.ReadSessions),
    ;

    companion object {
        fun parse(name: String): HostApiEvent? = entries.firstOrNull { it.wireName == name }
    }
}

/** A message the host sends to the plugin: `event/notify` or `event/dropped`. */
internal data class HostApiNotification(val method: String, val params: Map<String, Any?>)

/**
 * One instance's bounded event queue. Publishers never block on the plugin: when the queue
 * is full the oldest entry is discarded and counted, and the next [drain] starts with an
 * `event/dropped` notification, because the gap lies before everything still queued.
 */
internal class HostApiEventQueue(private val capacity: Int = DEFAULT_CAPACITY) {
    private val subscribed = HashSet<HostApiEvent>()
    private val queue = ArrayDeque<Pair<HostApiEvent, Map<String, Any?>>>()
    private var dropped = 0

    @Synchronized
    fun subscribe(event: HostApiEvent) {
        subscribed += event
    }

    /** Stops delivery and discards what is still queued for [event]. */
    @Synchronized
    fun unsubscribe(event: HostApiEvent) {
        subscribed -= event
        queue.removeAll { it.first == event }
    }

    @Synchronized
    fun isSubscribed(event: HostApiEvent): Boolean = event in subscribed

    /** Queues [data] when the plugin subscribed to [event]; otherwise ignores it. */
    @Synchronized
    fun publish(event: HostApiEvent, data: Map<String, Any?>) {
        if (event !in subscribed) return
        if (queue.size >= capacity) {
            queue.removeFirst()
            dropped++
        }
        queue.addLast(event to data)
    }

    /** Takes everything queued, oldest first, preceded by a drop notice when events were lost. */
    @Synchronized
    fun drain(): List<HostApiNotification> {
        val out = ArrayList<HostApiNotification>(queue.size + 1)
        if (dropped > 0) {
            out += HostApiNotification("event/dropped", mapOf("count" to dropped))
            dropped = 0
        }
        queue.mapTo(out) { (event, data) ->
            HostApiNotification("event/notify", mapOf("event" to event.wireName, "data" to data))
        }
        queue.clear()
        return out
    }

    companion object {
        const val DEFAULT_CAPACITY = 256
    }
}
