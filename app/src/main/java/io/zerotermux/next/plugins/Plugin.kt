package io.zerotermux.next.plugins

import io.zerotermux.next.environment.Distribution
import io.zerotermux.next.environment.LinuxEnvironment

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
    val sourceUrl: String,
    /** null means every environment. */
    val worksIn: List<Distribution>?,
    val uiChanges: List<Int>,
    val execChanges: List<Int>,
    val whatsNew: Int,
    /** Icon shipped by the plugin; plugins without one show the first letter of their name. */
    val icon: Int? = null,
) {
    fun appliesTo(environment: LinuxEnvironment) = worksIn == null || environment.distribution in worksIn
}

/** [environments] null means the plugin applies everywhere and has no per-environment choice. */
internal data class PluginInstall(val version: String, val enabled: Boolean, val environments: Set<Long>? = null)
