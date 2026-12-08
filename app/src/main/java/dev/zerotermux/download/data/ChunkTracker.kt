package dev.zerotermux.download.data

import dev.zerotermux.download.DownloadResult
import java.io.File
import java.io.IOException

/**
 * Verifies each [dev.zerotermux.download.DownloadChunks] block as soon as its bytes are all
 * written; a block whose hash differs is queued again as its own segment so only it is
 * re-fetched. Verification is disabled during the single-stream fallback, where blocks
 * cannot be fetched individually anyway; the whole-file hash still guards the result.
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
    private val filled = LongArray(expectedSha256.size)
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
                if (index !in filled.indices) break
                val blockEnd = index * chunkSize + chunkLength(index)
                val overlap = minOf(remaining, blockEnd - pos)
                filled[index] += overlap
                pos += overlap
                remaining -= overlap
                if (filled[index] >= chunkLength(index) &&
                    !verified[index] && !verifying[index]
                ) {
                    verifying[index] = true
                    completed += index
                }
            }
        }
        return completed
    }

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
                filled[index] = 0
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
     * Rebuilds per-block fill counts from the persisted segments after a resume.
     * Blocks already full are trusted: they were verified or accepted by an earlier
     * run, and the final whole-file hash remains the authority.
     */
    fun restoreCoverage(covered: List<Pair<Long, Long>>) {
        synchronized(lock) {
            for ((rangeStart, rangeEnd) in covered) {
                var pos = rangeStart
                while (pos < rangeEnd) {
                    val index = (pos / chunkSize).toInt()
                    if (index !in filled.indices) break
                    val blockEnd = index * chunkSize + chunkLength(index)
                    val overlap = minOf(rangeEnd, blockEnd) - pos
                    if (overlap <= 0) break
                    filled[index] += overlap
                    pos += overlap
                }
            }
            for (index in filled.indices) {
                if (filled[index] >= chunkLength(index)) verified[index] = true
            }
        }
    }
}
