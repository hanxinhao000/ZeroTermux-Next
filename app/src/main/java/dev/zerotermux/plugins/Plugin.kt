package dev.zerotermux.plugins

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.allows

internal data class Plugin(
    val id: String,
    val name: Int,
    val summary: Int,
    val about: Int,
    val developer: String?,
    val developerRes: Int?,
    val verified: Boolean,
    val version: String,
    val installs: String,
    val license: String,
    /** Full https URL of the source or homepage. */
    val sourceUrl: String,
    /** Full https URL of the issue tracker; null hides the feedback row. */
    val feedbackUrl: String? = null,
    /** null means every environment. */
    val worksIn: List<Distribution>?,
    val uiChanges: List<Int>,
    val execChanges: List<Int>,
    val whatsNew: Int,
    /** Icon shipped by the plugin; plugins without one show the first letter of their name. */
    val icon: Int? = null,
    /** Runtimes the plugin declares it supports; null means all of them. */
    val runtimes: Set<RuntimeKind>? = null,
) {
    fun appliesTo(environment: LinuxEnvironment) =
        (worksIn == null || environment.distribution in worksIn) && runtimes.allows(environment.runtime)
}

/** [environments] null means the plugin applies everywhere and has no per-environment choice. */
internal data class PluginInstall(val version: String, val enabled: Boolean, val environments: Set<Long>? = null)
