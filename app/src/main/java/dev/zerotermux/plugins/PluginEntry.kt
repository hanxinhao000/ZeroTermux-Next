package dev.zerotermux.plugins

import androidx.compose.ui.graphics.vector.ImageVector
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.PackageOrigin
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.allows

/**
 * One plugin as the market and detail pages show it, built from a catalog entry
 * ([PluginItem] mapped in the app layer) or an installed plugin's manifest
 * ([InstalledPlugin]). Fields the source cannot provide are null and the page hides them.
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
    /** os-release words (or `termux`) the plugin declares; null means every environment. */
    val environments: Set<String>?,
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
    /** What the scripts need from an environment; data-only plugins run no scripts. */
    val requires: PluginRequires,
    /** Parsed monochrome SVG icon from the plugin package or catalog; null shows the initial. */
    val vectorIcon: ImageVector? = null,
    /** The "Behavior" group of a schema 3 plugin's changes; empty for other entries. */
    val behaviors: List<BehaviorLine> = emptyList(),
    /** Some intercept runs in the app's isolated JS engine; the pages say what that can reach. */
    val usesJsEngine: Boolean = false,
    /** A script or program runs inside an environment; false for data-only and JS-only plugins. */
    val runsEnvironmentCode: Boolean = true,
) {
    fun appliesTo(environment: LinuxEnvironment): Boolean {
        val applies = (environments == null || environmentsMatch(environments, environment)) &&
            runtimes.allows(environment.runtime)
        // Script-running plugins need an engine that can host them and the declared
        // requirements; data-only ones need neither. The market has no profile at hand, so
        // PRoot counts with its default fake root.
        return applies && (
            dataOnly ||
                environment.runtime in SCRIPT_HOST_RUNTIMES &&
                requires.metIn(environment, scriptRunsAsRoot(environment.runtime, null))
            )
    }

    /** The environments this entry may be installed into, by id. */
    fun applicableEnvironmentIds(environments: List<LinuxEnvironment>): Set<Long> =
        environments.filter { appliesTo(it) }.mapTo(HashSet()) { it.id }

    /** True when [install] is older than the version this entry advertises. */
    fun updateAvailable(install: PluginInstall): Boolean =
        compareVersions(install.version, version) < 0
}

/** Whether the user's scope choice lets the plugin touch [environment]; null scope is everywhere. */
internal fun PluginInstall.appliesTo(environment: LinuxEnvironment): Boolean =
    environments == null || environment.id in environments

/**
 * The plugins the environment details page lists for [environment]: entries whose
 * declarations cover it and whose install scope includes it, paired with that install state.
 */
internal fun pluginsInstalledFor(
    entries: List<PluginEntry>,
    installed: Map<String, PluginInstall>,
    environment: LinuxEnvironment,
): List<Pair<PluginEntry, PluginInstall>> =
    entries.mapNotNull { entry ->
        installed[entry.id]
            ?.takeIf { entry.appliesTo(environment) && it.appliesTo(environment) }
            ?.let { entry to it }
    }
