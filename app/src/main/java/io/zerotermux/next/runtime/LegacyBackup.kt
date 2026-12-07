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

/**
 * What the original app recorded about itself in xinhao_system.infoJson at the package root.
 * [systemName] is the name it suggested for the environment; [createdAt] is the optional time
 * field as epoch millis.
 */
internal data class LegacySystemInfo(
    val systemName: String,
    val createdAt: Long?,
)

/**
 * A Linux rootfs a backup package carries for its own PRoot launchers, typically unpacked under
 * home/. [pathInArchive] is the rootfs directory in archive
 * path form, e.g. data/data/com.termux/files/home/Debian; the os-release fields are null when
 * the rootfs has no readable os-release file.
 */
internal data class EmbeddedRootfs(
    val pathInArchive: String,
    val id: String?,
    val versionId: String?,
    val prettyName: String?,
    /** True when a PRoot launch script named the rootfs; false when found through os-release. */
    val fromScript: Boolean,
)

/**
 * What the import screen needs to know about a legacy backup package before offering choices:
 * the recorded system name, the embedded rootfs images and the architecture of the Termux
 * binaries (mismatched architectures are refused, doc/runtime.md).
 */
internal data class LegacyBackupInspection(
    /** Default name for the imported Termux environment; null when the info file is unusable. */
    val systemName: String?,
    val embeddedRootfs: List<EmbeddedRootfs>,
    /** Architecture of the first ELF under usr/bin; Unknown when there is none to read. */
    val usrBinArchitecture: ElfArchitecture,
)
