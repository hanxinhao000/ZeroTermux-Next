package dev.zerotermux.plugins

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.PackageOrigin
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.allows

/**
 * One plugin as the market and detail pages show it, built from a catalog entry
 * ([PluginItem] mapped in the app layer), a catalog example ([Plugin]) or an installed
 * plugin's manifest ([InstalledPlugin]). Fields the source cannot provide are null and the
 * page hides them.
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
    /** The installed plugin behind this entry; null for catalog entries not yet installed. */
    val installed: InstalledPlugin?,
    /** Official or community, as the download catalog declares; null shows no tag. */
    val origin: PackageOrigin?,
    /** The person who shared a community package; null for official and local entries. */
    val sharedBy: String?,
    /**
     * True when every contribution is a data file the app reads itself: such a plugin needs
     * no script host, so it applies to every runtime its other declarations allow.
     */
    val dataOnly: Boolean,
) {
    fun appliesTo(environment: LinuxEnvironment): Boolean {
        val applies = (worksIn == null || environment.distribution in worksIn) &&
            runtimes.allows(environment.runtime)
        // Script-running plugins need an engine that can host them; data-only ones do not.
        return applies && (dataOnly || environment.runtime in SCRIPT_HOST_RUNTIMES)
    }

    /** True when [install] is older than the version this entry advertises. */
    fun updateAvailable(install: PluginInstall): Boolean =
        compareVersions(install.version, version) < 0
}
