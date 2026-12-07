package io.zerotermux.next.download

import io.zerotermux.next.download.data.SegmentedDownloader
import java.io.File
import java.security.MessageDigest
import kotlin.random.Random
import kotlinx.coroutines.flow.Flow

/** Shared helpers for the downloader tests; each test class keeps its own sites and targets. */

internal fun testContent(size: Int, seed: Long): ByteArray = Random(seed).nextBytes(size)

internal fun testSha256(data: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(data)
        .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

internal fun testSha256(data: ByteArray, start: Int, length: Int): String =
    MessageDigest.getInstance("SHA-256")
        .digest(data.copyOfRange(start, start + length))
        .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

internal fun testRequestFor(
    data: ByteArray,
    path: String = "file.bin",
    chunks: DownloadChunks? = null,
) = DownloadRequest(
    path = path,
    sha256 = testSha256(data),
    size = data.size.toLong(),
    chunks = chunks,
)

/** A downloader wired for local tests: insecure http allowed, generous defaults. */
internal fun testDownloader(
    sites: List<DownloadSite>,
    speedCheckIntervalMs: Long = 60_000,
    initialConnections: Int = 8,
    maxConnections: Int = 24,
    minSegmentBytes: Long = 1024L * 1024,
    smallFileThresholdBytes: Long = 4L * 1024 * 1024,
    minSplitPartBytes: Long = 256L * 1024,
    stateSaveIntervalMs: Long = 2_000,
    stateSaveBytes: Long = 256L * 1024,
    chunkMaxAttempts: Int = 3,
    connectTimeoutMs: Int = 10_000,
    readTimeoutMs: Int = 20_000,
    retryBaseDelayMs: Long = 1_000,
    retryMaxDelayMs: Long = 30_000,
    noProgressTimeoutMs: Long = 300_000,
    stallCheckIntervalMs: Long = 1_000,
    networkState: Flow<NetworkState>? = null,
    availableSpaceBytes: (File) -> Long = { it.usableSpace },
) = SegmentedDownloader(
    sites = sites,
    allowInsecureHttp = true,
    speedCheckIntervalMs = speedCheckIntervalMs,
    initialConnections = initialConnections,
    maxConnections = maxConnections,
    minSegmentBytes = minSegmentBytes,
    smallFileThresholdBytes = smallFileThresholdBytes,
    minSplitPartBytes = minSplitPartBytes,
    stateSaveIntervalMs = stateSaveIntervalMs,
    stateSaveBytes = stateSaveBytes,
    chunkMaxAttempts = chunkMaxAttempts,
    connectTimeoutMs = connectTimeoutMs,
    readTimeoutMs = readTimeoutMs,
    retryBaseDelayMs = retryBaseDelayMs,
    retryMaxDelayMs = retryMaxDelayMs,
    noProgressTimeoutMs = noProgressTimeoutMs,
    stallCheckIntervalMs = stallCheckIntervalMs,
    networkState = networkState,
    availableSpaceBytes = availableSpaceBytes,
)
