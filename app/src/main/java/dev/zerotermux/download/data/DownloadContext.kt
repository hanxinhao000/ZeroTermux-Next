package dev.zerotermux.download.data

import dev.zerotermux.download.DownloadProgress
import dev.zerotermux.download.DownloadRequest
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow

/** Per-download bookkeeping: files, counters and timing state. */
internal class DownloadContext(
    val request: DownloadRequest,
    val targetFile: File,
    val partFile: File,
    val stateFile: File,
    val progress: MutableStateFlow<DownloadProgress>,
    val pool: SegmentPool,
    val stateSaveIntervalMs: Long,
    val stateSaveBytes: Long,
    val resumeCoverage: List<Pair<Long, Long>>,
    val chunkTracker: ChunkTracker?,
) {
    /** Bytes the saved state already covers; merged so overlaps cannot double count. */
    val resumeBytes: Long = mergeHoles(resumeCoverage).sumOf { it.second - it.first }

    val totalDownloaded = AtomicLong(0)
    val streamDone = AtomicLong(0)
    /** Farthest offset any stream attempt has reached; retries restart at zero. */
    val streamBestOffset = AtomicLong(0)
    val lastSpeedBytesPerSecond = AtomicLong(0)
    val stateLock = Any()

    @Volatile
    var lastPersistMs = 0L

    @Volatile
    var lastPersistBytes = 0L

    /** Bytes of the target confirmed on disk: resume coverage plus live segment coverage. */
    fun downloadedBytes(): Long = resumeBytes + pool.downloadedBytes()
}

internal fun emitProgress(ctx: DownloadContext, control: DownloadControl) {
    val inStream = control.inStreamPhase.get()
    ctx.progress.value = DownloadProgress(
        downloadedBytes = if (inStream) ctx.streamDone.get() else ctx.downloadedBytes(),
        totalBytes = ctx.request.size,
        connectionCount = if (inStream) 1 else control.activeWorkers.get(),
        speedBytesPerSecond = ctx.lastSpeedBytesPerSecond.get(),
    )
}
