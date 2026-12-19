package dev.zerotermux.plugins

import dev.zerotermux.plugins.layout.TerminalLayoutProblem
import dev.zerotermux.plugins.deps.PluginDependencyResolution
import dev.zerotermux.plugins.deps.UnmetDependency

/**
 * What importing a `.ztplugin` file produced, phrased for the interface: the data layer maps
 * its package-check failures onto [PluginRejectReason] so pages never see package internals.
 */
internal sealed interface PluginImportResult {
    /** Installed (or updated) successfully; [pluginId] opens its detail page. */
    data class Installed(val pluginId: String) : PluginImportResult

    /** The package failed a check; [reason] names which one for the error text. */
    data class Rejected(
        val reason: PluginRejectReason,
        val detail: PluginRejectDetail? = null,
    ) : PluginImportResult

    /** The manifest requires a newer app than this build. */
    data class NeedsNewerApp(val minAppVersion: Int) : PluginImportResult

    /**
     * A dependency the manifest declares cannot be satisfied — missing, too old, not in the
     * download catalog, or part of a cycle — so nothing was installed; [unmet] lists every
     * failing edge for the interface to word.
     */
    data class DependenciesUnmet(val unmet: List<UnmetDependency>) : PluginImportResult
}

/**
 * What checking a picked `.ztplugin` file found, shown on the confirm page before anything
 * is installed: [Ready] carries the manifest and the plugin it would update, when there is
 * one; the other variants are the same outcomes [PluginImportResult] reports after a failed
 * install attempt.
 */
internal sealed interface PluginInspection {
    data class Ready(
        val manifest: PluginManifest,
        val existing: InstalledPlugin?,
        val dependencyResolution: PluginDependencyResolution? = null,
    ) : PluginInspection

    data class Rejected(
        val reason: PluginRejectReason,
        val detail: PluginRejectDetail? = null,
    ) : PluginInspection

    data class NeedsNewerApp(val minAppVersion: Int) : PluginInspection
}

/** Why a `.ztplugin` package was rejected, one value per check in doc/plugins.md. */
internal enum class PluginRejectReason {
    NotAZip,
    MissingManifest,
    InvalidManifest,
    UnsafePath,
    SymbolicLink,
    TooManyEntries,
    FileTooLarge,
    PackageTooLarge,
    MissingFile,
    IoError,
}

/** Which contributed data file a package check rejected, for the rejection detail. */
internal enum class PluginDataFileKind { ColorScheme, KeyLayout, PanelSchema }

/**
 * Extra detail a rejection carries beyond its coarse [PluginRejectReason], so the
 * interface can name the exact file and problem kind without parsing package internals.
 */
internal sealed interface PluginRejectDetail {
    /** A contributed data file failed its install-time format check. */
    data class InvalidDataFile(val path: String, val kind: PluginDataFileKind) : PluginRejectDetail

    /**
     * A contributed page file failed component-model validation; [problems] names each
     * location inside the file, what is wrong and how to fix it.
     */
    data class InvalidPageFile(val path: String, val problems: List<PluginPageProblem>) : PluginRejectDetail

    /** A package terminal layout cannot be drawn; [problems] locate each fault inside [path]. */
    data class InvalidLayoutFile(val path: String, val problems: List<TerminalLayoutProblem>) : PluginRejectDetail
}
