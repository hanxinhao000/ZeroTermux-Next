package dev.zerotermux.download.data

import java.net.HttpURLConnection
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

/**
 * One fetchable range of the target file. [done] counts the contiguous bytes already
 * written from [start]; [endExclusive] shrinks and [dead] flips when a tail split hands
 * the back half to another worker.
 */
internal class DownloadSegment(start: Long, endExclusive: Long) {
    val start = start
    /** Shrinks when a tail split hands the back half to another worker. */
    @Volatile
    var endExclusive = endExclusive
    val done = AtomicLong(0)
    /** Set when a tail split replaced this segment; its halves carry the coverage. */
    @Volatile
    var dead = false
    /** The in-flight connection, so a split can drop it immediately. */
    @Volatile
    var activeConn: HttpURLConnection? = null
    /**
     * Serializes byte commits against tail splits: a writer holds it while a buffer
     * lands, and [SegmentPool.split] holds it while snapshotting [done], so the
     * split always sees every committed write and never a half-updated counter.
     */
    val commitLock = Any()
    val length: Long get() = endExclusive - start
}

/**
 * The work queue and registry for one download. Pending segments are handed to waiting
 * workers; finished ones stay in [allSegments] so tiling and progress still see them.
 * A worker waiting in [take] suspends on [tickle] until work, a split or the close
 * arrives; [closed] only blocks empty waits, offered work is always takeable.
 */
internal class SegmentPool {
    private val lock = Any()
    private val pending = ArrayDeque<DownloadSegment>()
    private val active = HashSet<DownloadSegment>()
    private val allSegments = mutableListOf<DownloadSegment>()
    private var closed = false
    private val waiting = AtomicInteger(0)
    val tickle = MutableStateFlow(0)

    fun addAll(segments: List<DownloadSegment>) {
        synchronized(lock) {
            allSegments += segments
            pending.addAll(segments)
        }
        tickle.update { it + 1 }
    }

    fun offer(segment: DownloadSegment) {
        synchronized(lock) {
            allSegments += segment
            pending.addLast(segment)
        }
        tickle.update { it + 1 }
    }

    fun close() {
        synchronized(lock) { closed = true }
        tickle.update { it + 1 }
    }

    /** Next segment to fetch, or null once closed or fully done. Suspends while empty. */
    suspend fun take(): DownloadSegment? {
        while (true) {
            var result: DownloadSegment? = null
            var exit = false
            var version = 0
            var waited = false
            synchronized(lock) {
                while (pending.isNotEmpty()) {
                    val candidate = pending.pollFirst() ?: break
                    if (!candidate.dead && candidate.done.get() < candidate.length) {
                        active += candidate
                        result = candidate
                        break
                    }
                }
                if (result == null) {
                    if (closed || allDoneLocked()) {
                        exit = true
                    } else {
                        waiting.incrementAndGet()
                        waited = true
                        version = tickle.value
                    }
                }
            }
            if (result != null) return result
            if (exit) return null
            try {
                tickle.first { it != version }
            } finally {
                if (waited) waiting.decrementAndGet()
            }
        }
    }

    /** Marks a segment as no longer in flight; closes the pool when nothing is left. */
    fun finish(segment: DownloadSegment) {
        synchronized(lock) {
            active -= segment
            if (allDoneLocked()) closed = true
        }
        tickle.update { it + 1 }
    }

    private fun allDoneLocked(): Boolean =
        allSegments.none { !it.dead && it.done.get() < it.length }

    fun allDone(): Boolean = synchronized(lock) { allDoneLocked() }

    /** Segments still missing bytes, pending or in flight. */
    fun incompleteCount(): Int = synchronized(lock) {
        (pending + active).count { !it.dead && it.done.get() < it.length }
    }

    /** Workers parked in [take]; these are the connections free for tail work. */
    fun idleCount(): Int = waiting.get()

    /** The incomplete segment with the most bytes left, for tail splitting. */
    fun largestRemaining(): DownloadSegment? = synchronized(lock) {
        (pending + active)
            .filter { !it.dead && it.done.get() < it.length }
            .maxByOrNull { it.endExclusive - (it.start + it.done.get()) }
    }

    /**
     * Cuts [segment] at [mid]: the front keeps its progress and the back becomes a new
     * queued segment. The snapshot runs under the segment's [DownloadSegment.commitLock]
     * so it sees a consistent [DownloadSegment.done]; bytes already written past [mid]
     * carry over to the back segment instead of being fetched again. Writes are still
     * capped at the new endExclusive before the connection is dropped.
     */
    fun split(segment: DownloadSegment, mid: Long): Boolean {
        val front: DownloadSegment
        val back: DownloadSegment
        synchronized(segment.commitLock) {
            if (segment.dead || mid <= segment.start || mid >= segment.endExclusive) {
                return false
            }
            val done = segment.done.get()
            front = DownloadSegment(segment.start, mid).also {
                it.done.set(minOf(done, mid - segment.start))
            }
            back = DownloadSegment(mid, segment.endExclusive).also {
                it.done.set((done - (mid - segment.start)).coerceIn(0L, it.length))
            }
            segment.dead = true
            segment.endExclusive = mid
        }
        synchronized(lock) {
            allSegments += front
            allSegments += back
            pending.addLast(front)
            pending.addLast(back)
        }
        segment.activeConn?.disconnect()
        tickle.update { it + 1 }
        return true
    }

    /**
     * Bytes confirmed written, for progress; dead segments are excluded and the
     * covered intervals are merged first so a redo segment overlapping finished
     * coverage is not counted twice.
     */
    fun downloadedBytes(): Long = synchronized(lock) {
        val covered = allSegments
            .filter { !it.dead }
            .mapNotNull { segment ->
                val end = segment.start + minOf(segment.done.get(), segment.length)
                if (end > segment.start) segment.start to end else null
            }
            .sortedBy { it.first }
        var total = 0L
        var coveredEnd = Long.MIN_VALUE
        for ((start, end) in covered) {
            if (start >= coveredEnd) {
                total += end - start
                coveredEnd = end
            } else if (end > coveredEnd) {
                total += end - coveredEnd
                coveredEnd = end
            }
        }
        total
    }

    fun snapshot(): List<DownloadSegment> = synchronized(lock) { allSegments.toList() }
}
