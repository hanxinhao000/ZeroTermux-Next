package dev.zerotermux.environment

import dev.zerotermux.runtime.ElfArchitecture
import java.io.File

/** The files tree as the original ZeroTermux archives it: the absolute path without its slash. */
internal const val TERMUX_FILES_ENTRY_PREFIX = "data/data/com.termux/files/"

/**
 * What a picked backup file turned out to be, decided by [dev.zerotermux.environment.data.BackupProbe]
 * before anything is unpacked. The creation screen prefills its review fields from this and the
 * app layer turns the choice into an environment (plus an optional Termux restore).
 */
internal sealed interface BackupInspection {

    /** Read through, but not a backup this app can restore. */
    data object Unsupported : BackupInspection

    /**
     * The file could not be read: the copy into app storage failed, or the archive could not
     * be opened or broke off mid-scan. Said apart from [Unsupported], because the remedy is a
     * good copy of the same file, not a different file.
     */
    data object Unreadable : BackupInspection

    /** The file is larger than the free space it would be copied into. */
    data object NoSpace : BackupInspection

    /**
     * The package's binaries are for a different CPU than this device's. Refused before any
     * unpacking, naming both architectures (doc/design.md).
     */
    data class ArchMismatch(
        val packageArch: ElfArchitecture,
        val deviceArch: ElfArchitecture,
    ) : BackupInspection

    /**
     * A Linux distribution archive: this app's own export (zerotermux-rootfs), a plain rootfs
     * pack, or a distro embedded inside an original ZeroTermux backup. [entryPrefix] is the
     * archive subtree holding the rootfs for the zerotermux-backup layout, null for the other
     * two whose prefixes are fixed.
     */
    data class Distro(
        /** Suggested environment name; null falls back to the distribution label. */
        val name: String?,
        /** Distribution bucket for the icon and label. */
        val distribution: Distribution,
        /** The distribution id recorded for the rootfs source, e.g. "debian". */
        val distributionId: String,
        /** The distribution release, e.g. "trixie"; blank when the archive does not say. */
        val release: String,
        /** The runtime the package was exported with, when it recorded one. */
        val runtime: RuntimeKind?,
        /** RootfsSource.format the archive unpacks with. */
        val format: String,
        /** RootfsSource.compression the archive unpacks with. */
        val compression: String,
        /** RootfsSource.entryPrefix for format "zerotermux-backup". */
        val entryPrefix: String?,
        /** Estimated unpacked size in bytes, for the space check and progress total. */
        val installedSize: Long,
        /** The package also carries a Termux usr/home tree worth offering as a second import. */
        val termuxOffered: Boolean,
        val createdAt: Long?,
    ) : BackupInspection

    /**
     * A Termux backup: the original ZeroTermux layout (data/data/com.termux/files/usr + home),
     * with or without this app's manifest. Imports into the single Termux environment.
     */
    data class TermuxEnv(
        val name: String?,
        val createdAt: Long?,
        /**
         * Where the files tree sits in the archive: the original ZeroTermux layout, a
         * "files/" tree, or the archive root for a `termux-backup` tar that holds usr/
         * directly. Ends with a slash, empty for the root.
         */
        val entryPrefix: String = TERMUX_FILES_ENTRY_PREFIX,
    ) : BackupInspection

    /**
     * The pinned Termux bootstrap archive itself: importing it creates a new native Termux
     * environment installed from this file instead of a download. [version] is the release
     * the app's registry pins, for display.
     */
    data class Bootstrap(val version: String) : BackupInspection

    /**
     * A bootstrap-shaped archive whose SHA-256 is not the pinned release's: the app accepts
     * only the bootstrap upstream/termux-bootstrap.json records, so this file cannot import.
     */
    data object BootstrapMismatch : BackupInspection
}

/**
 * A probed backup plus the local copy the import pipeline reads: the SAF pick is copied into
 * the app's files directory once — never cacheDir, whose contents installd may purge — and
 * every later step (source URL, unpack, retry) points at that file; PickedBackups owns its
 * lifecycle. [displayName] is the picked document's own name, which the review page shows.
 */
internal data class ProbedBackup(
    val inspection: BackupInspection,
    val file: File,
    val displayName: String,
)

/** The [RootfsSource] a distro inspection installs through; the file is already on-device. */
internal fun BackupInspection.Distro.toSource(file: File): RootfsSource = RootfsSource(
    itemId = "backup-import",
    url = "file://${file.absolutePath}",
    sha256 = "",
    size = file.length(),
    chunkSize = null,
    chunkSha256 = emptyList(),
    format = format,
    compression = compression,
    distribution = distributionId,
    release = release,
    installedSize = installedSize,
    entryPrefix = entryPrefix,
)

/**
 * Where one environment's export stands; the details page renders it and offers cancel while
 * [Running]. Lives in the package root so the ui layer never reaches into data/ for it.
 */
internal sealed interface ExportJob {
    data class Running(val packedBytes: Long) : ExportJob
    data object Done : ExportJob
    data class Failed(
        val reason: Reason,
        val exitCode: Int? = null,
        val detail: String? = null,
    ) : ExportJob

    enum class Reason { Unsupported, Pack, Io, Cancelled }
}
