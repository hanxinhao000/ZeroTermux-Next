package dev.zerotermux.download.data

import dev.zerotermux.download.DownloadSite
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Per-block coverage must track written intervals, not summed byte counts. */
class ChunkTrackerTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun tracker(
        chunkSize: Long,
        hashes: List<String>,
        fileSize: Long,
    ): ChunkTracker {
        val partFile = File(temporaryFolder.root, "part.bin")
        partFile.writeBytes(ByteArray(fileSize.toInt()))
        return ChunkTracker(
            chunkSize = chunkSize,
            expectedSha256 = hashes,
            fileSize = fileSize,
            partFile = partFile,
            pool = SegmentPool(),
            control = DownloadControl(
                sites = listOf(DownloadSite("https://example.com/")),
                allowInsecureHttp = false,
                connectTimeoutMs = 1_000,
                readTimeoutMs = 1_000,
            ),
            maxAttempts = 3,
        )
    }

    @Test
    fun writingTheSameRangeTwiceDoesNotCompleteTheBlock() {
        // A redo segment or a split tail can report the same file range twice;
        // only distinct bytes may count toward block completion.
        val tracker = tracker(
            chunkSize = 4,
            hashes = listOf("00".repeat(32)),
            fileSize = 4,
        )

        assertEquals(emptyList<Int>(), tracker.addWritten(0, 2))
        assertEquals(
            "the same two bytes reported again must not complete the block",
            emptyList<Int>(),
            tracker.addWritten(0, 2),
        )
        assertEquals(listOf(0), tracker.addWritten(2, 2))
    }

    @Test
    fun overlappingWritesUnionIntoFullCoverage() {
        val tracker = tracker(
            chunkSize = 4,
            hashes = listOf("00".repeat(32), "11".repeat(32)),
            fileSize = 8,
        )

        // [0,3) of block 0.
        assertEquals(emptyList<Int>(), tracker.addWritten(0, 3))
        // [2,6): block 0's [2,4) overlaps and completes it; block 1 gets [0,2).
        assertEquals(listOf(0), tracker.addWritten(2, 4))
        // Block 1's [2,4) completes it.
        assertEquals(listOf(1), tracker.addWritten(6, 2))
    }

    @Test
    fun coverageSpansChunkBoundaries() {
        val tracker = tracker(
            chunkSize = 4,
            hashes = listOf("00".repeat(32), "11".repeat(32)),
            fileSize = 8,
        )

        // One write covering [2,6) touches both blocks without completing either.
        assertEquals(emptyList<Int>(), tracker.addWritten(2, 4))
        // [0,2) finishes block 0; block 1 still waits for its [2,4).
        assertEquals(listOf(0), tracker.addWritten(0, 2))
        assertEquals(listOf(1), tracker.addWritten(6, 2))
    }

    @Test
    fun splitCarriesTheWrittenPrefixIntoTheBackSegment() {
        val pool = SegmentPool()
        val segment = DownloadSegment(0, 100)
        pool.addAll(listOf(segment))
        // The writer already committed 90 bytes when the tail split fires at 80:
        // the back half inherits the 10 bytes past the cut, not a clean slate.
        segment.done.set(90)

        assertTrue(pool.split(segment, 80))

        val live = pool.snapshot().filter { !it.dead }.sortedBy { it.start }
        assertEquals(2, live.size)
        assertEquals(80L, live[0].done.get())
        assertEquals(10L, live[1].done.get())
        assertTrue(segment.dead)
    }

    @Test
    fun inFlightVerificationIsVisibleUntilResolved() {
        val tracker = tracker(
            chunkSize = 4,
            hashes = listOf("00".repeat(32)),
            fileSize = 4,
        )

        assertEquals(listOf(0), tracker.addWritten(0, 4))
        // The block is queued for hashing but not resolved yet: a redo may still
        // come out of this window, so watchers must not call the pool done.
        assertTrue(tracker.hasInFlightVerifies())
        tracker.verify(0)
        assertFalse(tracker.hasInFlightVerifies())
    }

    @Test
    fun splitBeforeTheCutLeavesTheBackEmpty() {
        val pool = SegmentPool()
        val segment = DownloadSegment(0, 100)
        pool.addAll(listOf(segment))
        segment.done.set(60)

        assertTrue(pool.split(segment, 80))

        val live = pool.snapshot().filter { !it.dead }.sortedBy { it.start }
        assertEquals(2, live.size)
        assertEquals(60L, live[0].done.get())
        assertEquals(0L, live[1].done.get())
    }
}
