package dev.zerotermux.environment

/**
 * The catalog entry a rootfs environment downloads and unpacks, persisted with the environment so
 * a interrupted install can resume after a restart. Plain fields only: the catalog's own types
 * stay in the catalog package and the app layer maps between them.
 */
internal data class RootfsSource(
    /** The catalog item's id, for diagnostics and future re-resolution. */
    val itemId: String,
    /** Path relative to the download site root (no leading slash), a full https URL, or a local file:// path. */
    val url: String,
    /** SHA-256 of the whole archive, lowercase hex; empty for local file:// sources. */
    val sha256: String,
    /** Archive size in bytes. */
    val size: Long,
    /** Per-block checksums for large files; null when the catalog lists none. */
    val chunkSize: Long?,
    val chunkSha256: List<String>,
    /** Archive layout: zerotermux-backup, zerotermux-rootfs or rootfs-tar. */
    val format: String,
    /** Archive compression: zst, xz, gz, bz2 or none. */
    val compression: String,
    /** The Linux distribution id the catalog declares, e.g. debian. */
    val distribution: String,
    /** The distribution release the catalog declares, e.g. trixie. */
    val release: String,
    /** Size of the unpacked rootfs in bytes, for progress display. */
    val installedSize: Long,
    /**
     * For format "zerotermux-backup": the archive subtree that is the rootfs, e.g.
     * "data/data/com.termux/files/home/Debian" — the path the backup's own PRoot launcher
     * points at, resolved through the backup inspection before unpack. Null means the archive
     * has not been inspected yet; the unpacker refuses it rather than guessing which home/
     * child is the distro.
     */
    val entryPrefix: String? = null,
)
