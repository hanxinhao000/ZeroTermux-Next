package dev.zerotermux.plugins

/**
 * An installed plugin as the repair page shows it. Repair mode publishes no plugin list, so
 * this is read from disk on demand; only what the page acts on is kept.
 */
internal data class RepairPlugin(
    val id: String,
    val name: LocalizedText,
    val version: String,
    /** The version a rollback would restore; null when none is kept. */
    val previousVersion: String?,
    val enabled: Boolean,
)
