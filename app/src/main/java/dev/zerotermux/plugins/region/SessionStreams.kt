package dev.zerotermux.plugins.region

/** One direction of a local session's byte stream, and the region its links join. */
internal enum class SessionStreamDirection(val region: RegionId) {
    /** What the person types, pastes or sends from the remote web page (`session.input@1`). */
    Input(RegionContracts.SessionInput.id),

    /** What the session's program writes (`session.output@1`). */
    Output(RegionContracts.SessionOutput.id),
}

/**
 * The numbers of synchronous stream rewriting (protocol 3, 6.9), configuration rather than
 * constants: [linkMs] is a starting point until the round trips are measured on devices
 * (plan E6, P4-4), and programs are told it at their handshake.
 */
internal data class StreamBudgets(
    /** One link's time for one chunk; a late link lets the chunk through unchanged. */
    val linkMs: Long = 40,
    /** How long an output tail cut inside a character or escape sequence waits for the rest. */
    val tailWaitMs: Long = 10,
    /** Output waiting for its links past this bypasses them for the session. */
    val outputQueueBytes: Int = 256 * 1024,
    /** Input waiting for its links past this bypasses them for the session. */
    val inputQueueBytes: Int = 4 * 1024,
    /** A rewritten chunk larger than this is a failed link. */
    val maxChunkBytes: Int = 256 * 1024,
)

/** What a chunk came out as after its links. */
internal sealed interface StreamRewrite {
    /** Send or show [bytes]; [changedBy] names the plugins that rewrote it, outermost first. */
    class Bytes(val bytes: ByteArray, val changedBy: List<String> = emptyList()) : StreamRewrite

    /** [by]'s link dropped the chunk; nothing reaches the session. Input only. */
    data class Cancelled(val by: String) : StreamRewrite
}

/**
 * What one plugin did to one session's streams so far (protocol 3, 6.10): the counts the
 * terminal's plugin mark lists, never the bytes.
 */
internal data class StreamCounts(
    val inputRewritten: Int = 0,
    val inputCancelled: Int = 0,
    val outputRewritten: Int = 0,
    val failed: Int = 0,
    val timedOut: Int = 0,
)

/**
 * Round trips of one direction's links, kept for the latency measurement of plan E6: every
 * chunk's whole chain time and the slowest so far, plus the recent ones for percentiles.
 */
internal data class StreamLatency(
    val chunks: Long,
    val totalMs: Long,
    val maxMs: Long,
    /** The most recent chain times, oldest first. */
    val recentMs: List<Long>,
) {
    /** The [percent] percentile of [recentMs], or null when nothing was measured. */
    fun percentile(percent: Int): Long? {
        if (recentMs.isEmpty()) return null
        val sorted = recentMs.sorted()
        val index = ((percent / 100.0) * (sorted.size - 1)).toInt().coerceIn(0, sorted.lastIndex)
        return sorted[index]
    }
}

/** The person paused [pluginId] in one session from the terminal's plugin mark. */
internal data class SessionPause(val pluginId: String, val sessionId: Long)
