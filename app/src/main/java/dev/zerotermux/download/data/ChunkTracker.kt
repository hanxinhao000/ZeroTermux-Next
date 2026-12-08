package dev.zerotermux.download.data

import dev.zerotermux.download.DownloadResult
import java.io.File
import java.io.IOException

/**
 * Verifies each [dev.zerotermux.download.DownloadChunks] block as soon as its bytes are all
 * written; a block whose hash differs is queued again as its own segment so only it is
 * re-fetched. Verification is disabled during the single-stream fallback, where blocks
 * cannot be fetched individually anyway; the whole-file hash still guards the result.
 *
 * Coverage is tracked as written intervals per block, not summed byte counts: a redo
 * segment or a split tail can legitimately report the same file range twice, and only
 * distinct bytes may count toward block completion.
 */
internal class ChunkTracker(
    private val chunkSize: Long,
    private val expectedSha256: List<String>,
    private val fileSize: Long,
    private val partFile: File,
    private val pool: SegmentPool,
    private val control: DownloadControl,
    private val maxAttempts: Int,
) {
    /** Written sub-ranges per block, as [start, end) offsets inside the block. */
    private val covered = Array(expectedSha256.size) { mutableListOf<Pair<Long, Long>>() }
    private val verified = BooleanArray(expectedSha256.size)
    private val attempts = IntArray(expectedSha256.size)
    private val verifying = BooleanArray(expectedSha256.size)
    private val lock = Any()

    @Volatile
    var enabled = true
        private set

    fun disable() {
        enabled = false
    }

    /**
     * True while a completed block is being hashed. Its failure may still re-queue
     * the block as a segment, so the pool alone cannot call the download done.
     */
    fun hasInFlightVerifies(): Boolean = synchronized(lock) { verifying.any { it } }

    private fun chunkLength(index: Int): Long =
        minOf(chunkSize, fileSize - index * chunkSize)

    fun blockRange(index: Int): Pair<Long, Long> {
        val start = index * chunkSize
        return start to start + chunkLength(index)
    }

    /**
     * Accounts [count] bytes written at [position] and returns the indexes of blocks
     * that just became complete; the caller verifies them outside the lock.
     */
    fun addWritten(position: Long, count: Int): List<Int> {
        if (!enabled || count <= 0) return emptyList()
        val completed = mutableListOf<Int>()
        synchronized(lock) {
            var pos = position
            var remaining = count.toLong()
            while (remaining > 0) {
                val index = (pos / chunkSize).toInt()
                if (index !in covered.indices) break
                val blockEnd = index * chunkSize + chunkLength(index)
                val overlap = minOf(remaining, blockEnd - pos)
                addCoverage(index, pos - index * chunkSize, overlap)
                pos += overlap
                remaining -= overlap
                if (!verified[index] && !verifying[index] && isComplete(index)) {
                    verifying[index] = true
                    completed += index
                }
            }
        }
        return completed
    }

    /** Records [offset, offset + length) as written inside block [index]. */
    private fun addCoverage(index: Int, offset: Long, length: Long) {
        if (length <= 0) return
        val blockLength = chunkLength(index)
        val start = offset.coerceIn(0, blockLength)
        val end = (offset + length).coerceIn(0, blockLength)
        if (end > start) covered[index] += start to end
    }

    /** Union length of the block's written intervals; overlaps count once. */
    private fun coveredLength(index: Int): Long {
        val ranges = covered[index]
        if (ranges.isEmpty()) return 0
        var total = 0L
        var curStart = Long.MAX_VALUE
        var curEnd = Long.MIN_VALUE
        var open = false
        for ((first, second) in ranges.sortedBy { it.first }) {
            if (!open || first > curEnd) {
                if (open) total += curEnd - curStart
                curStart = first
                curEnd = second
                open = true
            } else {
                curEnd = maxOf(curEnd, second)
            }
        }
        if (open) total += curEnd - curStart
        return total
    }

    private fun isComplete(index: Int) = coveredLength(index) >= chunkLength(index)

    /** Hashes one completed block; a mismatch re-queues exactly that block's range. */
    fun verify(index: Int) {
        val actual = try {
            sha256Range(partFile, index * chunkSize, chunkLength(index))
        } catch (e: IOException) {
            null
        }
        resolve(index, actual != null && actual == expectedSha256[index].lowercase())
    }

    private fun resolve(index: Int, ok: Boolean) {
        var offer: Pair<Long, Long>? = null
        var failure: DownloadResult? = null
        synchronized(lock) {
            verifying[index] = false
            if (ok) {
                verified[index] = true
            } else {
                // The recorded coverage described bytes that failed the hash; the
                // redo must rebuild it from scratch or the same lie repeats.
                covered[index].clear()
                attempts[index]++
                if (attempts[index] >= maxAttempts) {
                    failure = DownloadResult.IoError(
                        "chunk $index failed SHA-256 verification $maxAttempts times",
                    )
                } else {
                    offer = blockRange(index)
                }
            }
        }
        failure?.let { control.fail(it) }
        offer?.let { (start, end) -> pool.offer(DownloadSegment(start, end)) }
    }

    /**
     * Rebuilds per-block coverage from the persisted segments after a resume.
     * Blocks already full are trusted: they were verified or accepted by an earlier
     * run, and the final whole-file hash remains the authority.
     */
    fun restoreCoverage(ranges: List<Pair<Long, Long>>) {
        synchronized(lock) {
            for ((rangeStart, rangeEnd) in ranges) {
                var pos = rangeStart
                while (pos < rangeEnd) {
                    val index = (pos / chunkSize).toInt()
                    if (index !in covered.indices) break
                    val blockEnd = index * chunkSize + chunkLength(index)
                    val overlap = minOf(rangeEnd, blockEnd) - pos
                    if (overlap <= 0) break
                    addCoverage(index, pos - index * chunkSize, overlap)
                    pos += overlap
                }
            }
            for (index in covered.indices) {
                if (isComplete(index)) verified[index] = true
            }
        }
    }
}
