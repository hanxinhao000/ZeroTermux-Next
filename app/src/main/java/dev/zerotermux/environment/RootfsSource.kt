package dev.zerotermux.environment

/**
 * The catalog entry a rootfs environment downloads and unpacks, persisted with the environment so
 * a interrupted install can resume after a restart. Plain fields only: the catalog's own types
 * stay in the catalog package and the app layer maps between them.
 */
internal data class RootfsSource(
    /** The catalog item's id, for diagnostics and future re-resolution. */
    val itemId: String,
    /** Path relative to the download site root (no leading slash), or a full https URL. */
    val url: String,
    /** SHA-256 of the whole archive, lowercase hex. */
    val sha256: String,
    /** Archive size in bytes. */
    val size: Long,
    /** Per-block checksums for large files; null when the catalog lists none. */
    val chunkSize: Long?,
    val chunkSha256: List<String>,
    /** Archive layout: zerotermux-backup, zerotermux-rootfs or rootfs-tar. */
    val format: String,
    /** Archive compression: xz, gz or none. */
    val compression: String,
    /** The Linux distribution id the catalog declares, e.g. debian. */
    val distribution: String,
    /** The distribution release the catalog declares, e.g. trixie. */
    val release: String,
    /** Size of the unpacked rootfs in bytes, for progress display. */
    val installedSize: Long,
)
