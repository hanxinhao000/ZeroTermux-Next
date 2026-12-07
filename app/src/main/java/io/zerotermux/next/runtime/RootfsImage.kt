package io.zerotermux.next.runtime

/**
 * One downloadable rootfs image on images.linuxcontainers.org.
 * [distribution], [release], [arch] and [build] are the path segments of its directory;
 * [url] points at rootfs.tar.xz and [sha256] is the checksum published next to it in SHA256SUMS.
 */
internal data class RootfsImage(
    val distribution: String,
    val release: String,
    val arch: String,
    val build: String,
    val url: String,
    val sha256: String,
)

/** A release the catalog offers: the site's directory names plus the name shown to people. */
internal data class RootfsRelease(
    val distribution: String,
    val release: String,
    val name: String,
)
