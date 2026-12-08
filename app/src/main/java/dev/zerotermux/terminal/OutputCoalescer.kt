package dev.zerotermux.terminal

/**
 * Merges a terminal's output byte stream into bounded pending chunks. A flooding session
 * (bare `yes`) produces reads far faster than the emulator can parse them; appending here and
 * draining once per frame turns thousands of small writes into a few large ones, while the
 * capacity cap pushes backpressure back to the reader thread instead of growing memory.
 *
 * Single-consumer by contract: only the frame ticker calls [drain], producers only call
 * [append], so ordering is preserved without extra synchronization beyond the monitor.
 */
internal class OutputCoalescer(private val maxBytes: Int) {

    private val lock = Any()
    private var buffer = ByteArray(0)
    private var size = 0

    /** The most bytes [append] accepts at once; larger writes are the caller's to slice. */
    val capacity: Int get() = maxBytes

    /** Bytes waiting for the next drain — observable for tests and backpressure tuning. */
    val pendingBytes: Int get() = synchronized(lock) { size }

    /**
     * Appends [length] bytes of [bytes] starting at [offset]. Returns false without appending
     * when they would push the pending total past [maxBytes]; the caller waits for a drain.
     */
    @Synchronized
    fun append(bytes: ByteArray, offset: Int, length: Int): Boolean {
        require(offset >= 0 && length >= 0 && offset + length <= bytes.size) {
            "bad append range: offset=$offset length=$length size=${bytes.size}"
        }
        if (length > maxBytes || size + length > maxBytes) return false
        if (buffer.size - size < length) {
            val grown = ByteArray(maxOf(buffer.size * 2, size + length, INITIAL_CAPACITY))
            System.arraycopy(buffer, 0, grown, 0, size)
            buffer = grown
        }
        System.arraycopy(bytes, offset, buffer, size, length)
        size += length
        return true
    }

    /** Takes everything pending as one array; null when empty. The next appends start fresh. */
    @Synchronized
    fun drain(): ByteArray? {
        if (size == 0) return null
        val out = if (size == buffer.size) buffer else buffer.copyOf(size)
        buffer = ByteArray(0)
        size = 0
        return out
    }

    private companion object {
        const val INITIAL_CAPACITY = 8192
    }
}
