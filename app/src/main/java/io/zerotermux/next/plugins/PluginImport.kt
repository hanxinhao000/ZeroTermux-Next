package io.zerotermux.next.plugins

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
