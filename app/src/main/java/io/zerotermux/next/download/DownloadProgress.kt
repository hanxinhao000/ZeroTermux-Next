package io.zerotermux.next.download

/** Snapshot of a running download; emitted through [io.zerotermux.next.download.data.SegmentedDownloader]. */
internal data class DownloadProgress(
    val downloadedBytes: Long,
    val totalBytes: Long,
    /** Connections currently fetching ranges; 1 while a single stream downloads the file. */
    val connectionCount: Int,
    /** Throughput of the most recent measurement window, in bytes per second. */
    val speedBytesPerSecond: Long,
)
