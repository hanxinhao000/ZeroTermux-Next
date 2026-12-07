package io.zerotermux.next.download

import java.io.File

/** Outcome of a download; every failure carries what a user-facing message needs. */
internal sealed interface DownloadResult {
    /**
     * [file] holds the verified content. [singleConnectionFallback] is true when a site
     * answered a Range request with a plain 200 and the file was re-fetched by one
     * connection instead of parallel segments.
     */
    data class Success(val file: File, val singleConnectionFallback: Boolean) : DownloadResult

    /** The finished file's SHA-256 or size differs from the request. */
    data class ChecksumMismatch(val expectedSha256: String, val actualSha256: String) : DownloadResult

    /** Free space at the destination is below the file size plus a safety margin. */
    data class InsufficientSpace(val requiredBytes: Long, val availableBytes: Long) : DownloadResult

    /**
     * No bytes arrived for the configured stall window while the network was up. The
     * partial file and its progress stay on disk; calling download again resumes them.
     */
    data class NoProgress(val downloadedBytes: Long, val message: String) : DownloadResult

    /** [DownloadSession.cancel] stopped the download; the partial file can be resumed. */
    data class Cancelled(val downloadedBytes: Long) : DownloadResult

    /** Transport, HTTP or filesystem failure that is not covered by the cases above. */
    data class IoError(val message: String) : DownloadResult
}
