package io.zerotermux.next.download

/** One file to fetch from a download site. */
internal data class DownloadRequest(
    /** Path relative to the site root, for example "plugins/example.ztplugin". */
    val path: String,
    /** Expected SHA-256 of the complete file, as lowercase hex. */
    val sha256: String,
    val size: Long,
    /** Optional per-block checksums; each finished block is verified as it completes. */
    val chunks: DownloadChunks? = null,
)
