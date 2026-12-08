package dev.zerotermux.plugins

/**
 * What importing a `.ztplugin` file produced, phrased for the interface: the data layer maps
 * its package-check failures onto [PluginRejectReason] so pages never see package internals.
 */
internal sealed interface PluginImportResult {
    /** Installed (or updated) successfully; [pluginId] opens its detail page. */
    data class Installed(val pluginId: String) : PluginImportResult

    /** The package failed a check; [reason] names which one for the error text. */
    data class Rejected(val reason: PluginRejectReason) : PluginImportResult

    /** The manifest requires a newer app than this build. */
    data class NeedsNewerApp(val minAppVersion: Int) : PluginImportResult
}

/**
 * What checking a picked `.ztplugin` file found, shown on the confirm page before anything
 * is installed: [Ready] carries the manifest and the plugin it would update, when there is
 * one; the other variants are the same outcomes [PluginImportResult] reports after a failed
 * install attempt.
 */
internal sealed interface PluginInspection {
    data class Ready(val manifest: PluginManifest, val existing: InstalledPlugin?) : PluginInspection

    data class Rejected(val reason: PluginRejectReason) : PluginInspection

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
