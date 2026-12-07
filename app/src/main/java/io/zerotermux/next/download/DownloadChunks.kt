package io.zerotermux.next.download

/**
 * Per-block checksums for files over the catalog's chunk threshold, as listed in
 * `catalog.json` (`chunks.chunkSize` and `chunks.sha256`). The file is cut into blocks of
 * [chunkSize] bytes; [sha256] holds each block's lowercase hex SHA-256 in order, the last
 * block possibly shorter.
 */
internal data class DownloadChunks(
    val chunkSize: Long,
    val sha256: List<String>,
)
