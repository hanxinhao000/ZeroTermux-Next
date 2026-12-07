package io.zerotermux.next.plugins.data

import io.zerotermux.next.plugins.CapabilityChanges
import io.zerotermux.next.plugins.ContributionKind
import io.zerotermux.next.plugins.DeclaredChanges
import io.zerotermux.next.plugins.PluginCapability
import io.zerotermux.next.plugins.PluginContributions
import io.zerotermux.next.plugins.PluginExecChange
import io.zerotermux.next.plugins.PluginManifest

/**
 * What [manifest] declares it changes, for the "What it changes" section of the plugin page
 * (doc/runtime.md, Plugins): [DeclaredChanges.ui] lists the extension points in use and
 * [DeclaredChanges.exec] what its scripts may do. The page maps each item to text.
 */
internal fun declaredChanges(manifest: PluginManifest): DeclaredChanges {
    val kinds = contributionKinds(manifest.contributions)
    return DeclaredChanges(
        ui = ContributionKind.entries.filter { it in kinds },
        exec = buildList {
            if (PluginCapability.Network in manifest.capabilities) add(PluginExecChange.AccessNetwork)
            if (PluginCapability.ModifyFiles in manifest.capabilities) add(PluginExecChange.ModifyFiles)
            if (PluginCapability.Background in manifest.capabilities) add(PluginExecChange.RunInBackground)
            if (runsScripts(manifest.contributions)) add(PluginExecChange.RunScripts)
        },
    )
}

/**
 * What changed between two manifest versions for the update flow: capabilities and
 * contribution kinds the new version declares and the old one did not. Items are listed in
 * enum order so the page can show "new" entries first.
 */
internal fun capabilityChanges(old: PluginManifest, new: PluginManifest): CapabilityChanges {
    val oldKinds = contributionKinds(old.contributions)
    val newKinds = contributionKinds(new.contributions)
    return CapabilityChanges(
        addedCapabilities = PluginCapability.entries.filter {
            it in new.capabilities && it !in old.capabilities
        },
        addedContributions = ContributionKind.entries.filter {
            it in newKinds && it !in oldKinds
        },
    )
}

private fun contributionKinds(contributions: PluginContributions): Set<ContributionKind> = buildSet {
    if (contributions.colorSchemes.isNotEmpty()) add(ContributionKind.ColorScheme)
    if (contributions.extraKeys.isNotEmpty()) add(ContributionKind.ExtraKeys)
    if (contributions.terminalActions.isNotEmpty()) add(ContributionKind.TerminalAction)
    if (contributions.panels.isNotEmpty()) add(ContributionKind.Panel)
    if (contributions.infoRows.isNotEmpty()) add(ContributionKind.InfoRow)
    if (contributions.runtimes.isNotEmpty()) add(ContributionKind.Runtime)
    if (contributions.backgroundTasks.isNotEmpty()) add(ContributionKind.BackgroundTask)
}

/** Color schemes and key layouts are data the app reads; every other contribution runs scripts. */
private fun runsScripts(contributions: PluginContributions): Boolean =
    contributions.terminalActions.isNotEmpty() ||
        contributions.panels.isNotEmpty() ||
        contributions.infoRows.isNotEmpty() ||
        contributions.runtimes.isNotEmpty() ||
        contributions.backgroundTasks.isNotEmpty()

/** Whether [version] is semantic versioning: `major.minor.patch` with optional pre-release and build metadata. */
internal fun isSemanticVersion(version: String): Boolean = parseSemver(version) != null

/**
 * Semantic-version order: the numeric core fields first, then the prerelease (a prerelease
 * sorts before the release with the same core; numeric identifiers sort before alphanumeric
 * ones, and a shorter identifier list sorts first). Build metadata is ignored. Versions that
 * do not parse compare equal, so a malformed string never fakes an ordering.
 */
internal fun compareVersions(a: String, b: String): Int {
    val va = parseSemver(a) ?: return 0
    val vb = parseSemver(b) ?: return 0
    return compareSemver(va, vb)
}

private fun compareSemver(a: Semver, b: Semver): Int {
    for ((x, y) in listOf(a.major to b.major, a.minor to b.minor, a.patch to b.patch)) {
        val order = compareNumericId(x, y)
        if (order != 0) return order
    }
    return comparePrerelease(a.prerelease, b.prerelease)
}

private fun comparePrerelease(a: List<String>, b: List<String>): Int {
    if (a.isEmpty() && b.isEmpty()) return 0
    if (a.isEmpty()) return 1
    if (b.isEmpty()) return -1
    for (i in 0 until minOf(a.size, b.size)) {
        val order = compareIdentifier(a[i], b[i])
        if (order != 0) return order
    }
    return a.size.compareTo(b.size)
}

private fun compareIdentifier(a: String, b: String): Int {
    val aNumeric = a.all(Char::isDigit)
    val bNumeric = b.all(Char::isDigit)
    return when {
        aNumeric && bNumeric -> compareNumericId(a, b)
        aNumeric -> -1
        bNumeric -> 1
        else -> a.compareTo(b)
    }
}

/** Numeric identifiers compare by value; digit strings of arbitrary length avoid overflow. */
private fun compareNumericId(a: String, b: String): Int {
    val x = a.trimStart('0')
    val y = b.trimStart('0')
    return x.length.compareTo(y.length).takeIf { it != 0 } ?: x.compareTo(y)
}

private class Semver(
    val major: String,
    val minor: String,
    val patch: String,
    /** Prerelease identifiers in order; empty for a normal release. */
    val prerelease: List<String>,
)

private val SEMVER = Regex(
    """(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)""" +
        """(?:-((?:0|[1-9]\d*|\d*[a-zA-Z-][0-9a-zA-Z-]*)(?:\.(?:0|[1-9]\d*|\d*[a-zA-Z-][0-9a-zA-Z-]*))*))?""" +
        """(?:\+([0-9a-zA-Z-]+(?:\.[0-9a-zA-Z-]+)*))?""",
)

private fun parseSemver(version: String): Semver? {
    val match = SEMVER.matchEntire(version) ?: return null
    val prerelease = match.groupValues[4]
        .takeIf { it.isNotEmpty() }
        ?.split('.')
        .orEmpty()
    return Semver(match.groupValues[1], match.groupValues[2], match.groupValues[3], prerelease)
}
