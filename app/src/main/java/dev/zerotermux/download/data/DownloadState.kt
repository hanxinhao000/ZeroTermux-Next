package dev.zerotermux.download.data

import dev.zerotermux.download.DownloadRequest
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal class StoredSegment(val start: Long, val endExclusive: Long, val done: Long)

internal class StoredState(val sha256: String, val size: Long, val segments: List<StoredSegment>)

/**
 * Turns undownloaded holes into fetch segments. Each hole is split into at most
 * [maxConnections] parts; a hole smaller than [minSegmentBytes] stays one segment.
 */
internal fun planSegments(
    holes: List<Pair<Long, Long>>,
    maxConnections: Int,
    minSegmentBytes: Long,
): List<DownloadSegment> {
    val segments = mutableListOf<DownloadSegment>()
    for ((holeStart, holeEnd) in mergeHoles(holes)) {
        val holeLength = holeEnd - holeStart
        if (holeLength <= 0) continue
        val parts = if (holeLength >= minSegmentBytes * maxConnections) {
            maxConnections
        } else {
            (holeLength / minSegmentBytes).toInt().coerceAtLeast(1)
        }
        val base = holeLength / parts
        var remainder = (holeLength % parts).toInt()
        var position = holeStart
        repeat(parts) {
            val extra = if (remainder > 0) {
                remainder--
                1L
            } else {
                0L
            }
            val length = base + extra
            segments += DownloadSegment(position, position + length)
            position += length
        }
    }
    return segments
}

/** Adjacent holes become one range so a resumed download keeps as much parallelism as possible. */
internal fun mergeHoles(holes: List<Pair<Long, Long>>): List<Pair<Long, Long>> {
    val sorted = holes.filter { it.second > it.first }.sortedBy { it.first }
    val merged = mutableListOf<Pair<Long, Long>>()
    for (hole in sorted) {
        val last = merged.lastOrNull()
        if (last != null && hole.first <= last.second) {
            merged[merged.lastIndex] = last.first to maxOf(last.second, hole.second)
        } else {
            merged += hole
        }
    }
    return merged
}

/** The parts of stored segments that still need bytes, as [start, endExclusive) pairs. */
internal fun remainingHoles(stored: List<StoredSegment>): List<Pair<Long, Long>> =
    stored.mapNotNull { segment ->
        val length = segment.endExclusive - segment.start
        val done = segment.done.coerceIn(0, length)
        if (done < length) (segment.start + done) to segment.endExclusive else null
    }

/**
 * Stored segments must cover the whole file exactly once for resume to be trustworthy;
 * the file is rewritten with completed gaps filled in, so this always holds.
 */
internal fun tilesFile(segments: List<StoredSegment>, size: Long): Boolean {
    if (segments.isEmpty()) return size == 0L
    var expected = 0L
    for (segment in segments) {
        if (segment.start != expected || segment.endExclusive <= segment.start ||
            segment.endExclusive > size ||
            segment.done !in 0..(segment.endExclusive - segment.start)
        ) {
            return false
        }
        expected = segment.endExclusive
    }
    return expected == size
}

/**
 * The coverage to persist: the union of every live segment's written prefix, tiled
 * over [0, size). Covered intervals become fully-done segments and the gaps between
 * them become empty ones, so the file always tiles exactly once even when a chunk
 * redo overlaps a segment that already completed. The next run derives its holes
 * from the gaps.
 */
internal fun tilingSegments(ctx: DownloadContext): List<DownloadSegment> {
    val size = ctx.request.size
    val poolCovered = ctx.pool.snapshot()
        .filter { !it.dead }
        .mapNotNull { segment ->
            val coveredEnd = minOf(segment.start + segment.done.get(), segment.endExclusive, size)
            val coveredStart = segment.start.coerceIn(0, size)
            if (coveredEnd > coveredStart) coveredStart to coveredEnd else null
        }
    val covered = (ctx.resumeCoverage + poolCovered).sortedBy { it.first }
    val merged = mutableListOf<Pair<Long, Long>>()
    for ((start, end) in covered) {
        val lastIndex = merged.lastIndex
        val last = merged.lastOrNull()
        if (last != null && start <= last.second) {
            merged[lastIndex] = last.first to maxOf(last.second, end)
        } else {
            merged += start to end
        }
    }
    val result = mutableListOf<DownloadSegment>()
    var position = 0L
    for ((start, end) in merged) {
        if (start > position) result += DownloadSegment(position, start)
        result += DownloadSegment(start, end).also { it.done.set(end - start) }
        position = end
    }
    if (position < size) result += DownloadSegment(position, size)
    return result
}

/**
 * Chunk blocks the persisted coverage claims complete get one hash check before
 * resume trusts them: bytes that failed verification may still sit in the stored
 * segments, and trusting them blindly would surface only as a whole-file mismatch
 * that wipes the download. Returns the file ranges of blocks whose bytes do not
 * match; they go back into the hole list and are fetched again.
 */
internal fun rejectedBlockRanges(
    covered: List<Pair<Long, Long>>,
    chunkSize: Long,
    expectedSha256: List<String>,
    fileSize: Long,
    partFile: File,
): List<Pair<Long, Long>> {
    val trusted = mergeHoles(covered)
    fun coversBlock(start: Long, end: Long): Boolean =
        trusted.any { it.first <= start && it.second >= end }
    val rejected = mutableListOf<Pair<Long, Long>>()
    var index = 0
    while (index * chunkSize < fileSize && index < expectedSha256.size) {
        val start = index * chunkSize
        val end = minOf(start + chunkSize, fileSize)
        if (coversBlock(start, end) &&
            !blockHashMatches(partFile, start, end - start, expectedSha256[index])
        ) {
            rejected += start to end
        }
        index++
    }
    return rejected
}

private fun blockHashMatches(
    partFile: File,
    start: Long,
    length: Long,
    expected: String,
): Boolean = try {
    sha256Range(partFile, start, length).equals(expected, ignoreCase = true)
} catch (e: IOException) {
    false
}

/** Removes the sorted [cuts] ranges from sorted, merged [covered] intervals. */
internal fun subtractRanges(
    covered: List<Pair<Long, Long>>,
    cuts: List<Pair<Long, Long>>,
): List<Pair<Long, Long>> {
    if (cuts.isEmpty()) return covered
    val result = mutableListOf<Pair<Long, Long>>()
    var cutIndex = 0
    for ((start, end) in covered) {
        var position = start
        while (cutIndex < cuts.size && cuts[cutIndex].second <= position) cutIndex++
        var i = cutIndex
        while (i < cuts.size && cuts[i].first < end) {
            val cut = cuts[i]
            if (cut.first > position) result += position to minOf(cut.first, end)
            position = maxOf(position, cut.second)
            if (position >= end) break
            i++
        }
        if (position < end) result += position to end
    }
    return result
}

internal fun persistState(ctx: DownloadContext, control: DownloadControl) {
    synchronized(ctx.stateLock) {
        val segments = if (control.inStreamPhase.get()) {
            listOf(
                DownloadSegment(0, ctx.request.size).also { it.done.set(ctx.streamDone.get()) },
            )
        } else {
            tilingSegments(ctx)
        }
        val json = stateJson(ctx.request, segments)
        val temporary = File(ctx.stateFile.path + ".tmp")
        try {
            temporary.writeText(json)
            Files.move(
                temporary.toPath(),
                ctx.stateFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (e: IOException) {
            // Progress persistence is best-effort; the download itself continues.
        } finally {
            temporary.delete()
        }
    }
}

internal fun stateJson(request: DownloadRequest, segments: List<DownloadSegment>): String = buildString {
    append("{\"sha256\":\"").append(request.sha256.lowercase())
    append("\",\"size\":").append(request.size)
    append(",\"segments\":[")
    segments.forEachIndexed { index, segment ->
        if (index > 0) append(',')
        append("{\"s\":").append(segment.start)
            .append(",\"e\":").append(segment.endExclusive)
            .append(",\"d\":").append(segment.done.get())
            .append('}')
    }
    append("]}")
}

internal fun readState(file: File): StoredState? {
    if (!file.isFile) return null
    val text = try {
        file.readText()
    } catch (e: IOException) {
        return null
    }
    val sha = STATE_SHA256.find(text)?.groupValues?.get(1) ?: return null
    val size = STATE_SIZE.find(text)?.groupValues?.get(1)?.toLongOrNull() ?: return null
    val segments = STATE_SEGMENT.findAll(text).map { match ->
        StoredSegment(
            start = match.groupValues[1].toLong(),
            endExclusive = match.groupValues[2].toLong(),
            done = match.groupValues[3].toLong(),
        )
    }.toList()
    return StoredState(sha, size, segments)
}

/** Persists at most every [DownloadContext.stateSaveBytes] new bytes or [DownloadContext.stateSaveIntervalMs]. */
internal fun maybePersist(control: DownloadControl, ctx: DownloadContext) {
    val now = System.currentTimeMillis()
    val written = if (control.inStreamPhase.get()) {
        ctx.streamDone.get()
    } else {
        ctx.totalDownloaded.get()
    }
    if (now - ctx.lastPersistMs >= ctx.stateSaveIntervalMs ||
        written - ctx.lastPersistBytes >= ctx.stateSaveBytes
    ) {
        ctx.lastPersistMs = now
        ctx.lastPersistBytes = written
        persistState(ctx, control)
    }
}

private val STATE_SHA256 = Regex(""""sha256":"([0-9a-fA-F]{64})"""")
private val STATE_SIZE = Regex(""""size":(\d+)""")
private val STATE_SEGMENT = Regex("""\{"s":(\d+),"e":(\d+),"d":(\d+)\}""")
