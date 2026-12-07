package io.zerotermux.next.runtime

/**
 * Compression the original ZeroTermux offered for its backup packages. Compress (.tar.Z) is no
 * longer offered there, but packages made by older versions can still exist.
 */
internal enum class LegacyCompression { Gzip, Bzip2, Xz, Compress }

/** Architecture of the binaries inside a backup, read from ELF headers; Unknown when unreadable. */
internal enum class ElfArchitecture { Arm64, Arm, X86_64, X86, Unknown }

internal data class LegacyBackupFile(
    val path: String,
    val compression: LegacyCompression,
    /** Epoch millis from the yyyy_MM_dd_HH_mm_ss name stamp, null when the file was renamed. */
    val createdAt: Long?,
)
