package dev.zerotermux.plugins

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.allows

/**
 * One plugin as the market and detail pages show it, built either from a catalog
 * example ([Plugin]) or from an installed plugin's manifest ([InstalledPlugin]).
 * Fields the source cannot provide are null and the page hides them.
 */
internal data class PluginEntry(
    val id: String,
    val name: LocalizedText,
    val summary: LocalizedText,
    val about: LocalizedText,
    val developer: String,
    val verified: Boolean,
    val version: String,
    /** Install count like "18k"; null when the source has none (installed plugins). */
    val installs: String?,
    val license: String,
    /** Full https URL of the source or homepage. */
    val sourceUrl: String,
    /** Full https URL of the issue tracker; null hides the feedback row. */
    val feedbackUrl: String?,
    /** Drawable resource of the plugin icon; null shows the name's first letter. */
    val icon: Int?,
    /** null means every environment. */
    val worksIn: List<Distribution>?,
    /** Runtimes the plugin declares it supports; null means all of them. */
    val runtimes: Set<RuntimeKind>?,
    val uiChanges: List<Int>,
    val execChanges: List<Int>,
    /** Changelog entries; null hides the section (installed plugins have no catalog entry). */
    val whatsNew: LocalizedText?,
    /** The installed plugin behind this entry; null for catalog examples. */
    val installed: InstalledPlugin?,
) {
    fun appliesTo(environment: LinuxEnvironment): Boolean {
        val applies = (worksIn == null || environment.distribution in worksIn) &&
            runtimes.allows(environment.runtime)
        // A real plugin's scripts need an engine that can host them.
        return applies && (installed == null || environment.runtime in SCRIPT_HOST_RUNTIMES)
    }
}
