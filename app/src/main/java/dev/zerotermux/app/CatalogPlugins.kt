package dev.zerotermux.app

import dev.zerotermux.catalog.CatalogOrigin
import dev.zerotermux.catalog.PluginItem
import dev.zerotermux.download.DownloadChunks
import dev.zerotermux.environment.PackageOrigin
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.PluginEntry
import dev.zerotermux.plugins.PluginPackageRequest
import dev.zerotermux.plugins.dataOnly
import dev.zerotermux.plugins.declaredChanges
import dev.zerotermux.plugins.execLabels
import dev.zerotermux.plugins.labelRes
import dev.zerotermux.plugins.runsEnvironmentCode
import dev.zerotermux.plugins.usesJsEngine
import dev.zerotermux.plugins.ui.toEntry

/**
 * A catalog plugin item as a market [PluginEntry]. The entry advertises the catalog's
 * version — an installed plugin with the same id keeps its own version on [PluginEntry.installed],
 * so [PluginEntry.updateAvailable] can tell an update apart from an equal or newer install.
 */
internal fun PluginItem.toEntry(installed: InstalledPlugin?): PluginEntry {
    val changes = declaredChanges(manifest)
    return PluginEntry(
        id = id,
        name = manifest.name,
        summary = manifest.summary,
        about = manifest.description,
        developer = manifest.developer,
        verified = developerVerified,
        version = version,
        installs = formatPluginInstalls(installs),
        license = manifest.license,
        sourceUrl = manifest.sourceUrl,
        feedbackUrl = manifest.feedbackUrl,
        icon = null,
        environments = manifest.environments,
        runtimes = runtimes,
        uiChanges = changes.ui.map { it.labelRes },
        execChanges = changes.execLabels,
        whatsNew = null,
        installed = installed,
        origin = when (origin) {
            CatalogOrigin.Official -> PackageOrigin.Official
            CatalogOrigin.Community -> PackageOrigin.Community
        },
        sharedBy = sharedBy,
        dataOnly = manifest.dataOnly,
        requires = manifest.requires,
        vectorIcon = installed?.icon ?: icon,
        usesJsEngine = manifest.usesJsEngine,
        runsEnvironmentCode = manifest.runsEnvironmentCode,
    )
}

/**
 * The market list: catalog plugins first (a catalog entry and its installed copy merge into
 * one row), then installed plugins the catalog does not list.
 */
internal fun pluginMarketEntries(
    catalogItems: List<PluginItem>,
    installedPlugins: List<InstalledPlugin>,
): List<PluginEntry> {
    val installedById = installedPlugins.associateBy { it.id }
    val catalogIds = catalogItems.mapTo(HashSet()) { it.id }
    return catalogItems.map { it.toEntry(installedById[it.id]) } +
        installedPlugins.filter { it.id !in catalogIds }.map { it.toEntry() }
}

/** The download request an install or update of this item starts; [installScope] rides to the confirm page. */
internal fun PluginItem.toPackageRequest(installScope: Set<Long>?): PluginPackageRequest =
    PluginPackageRequest(
        pluginId = id,
        url = url,
        sha256 = sha256,
        size = size,
        chunks = chunks?.let { DownloadChunks(chunkSize = it.chunkSize, sha256 = it.sha256) },
        installScope = installScope,
    )

/** Install counts read like "18k"/"9.6k": one decimal under 100 units, whole above. */
internal fun formatPluginInstalls(count: Long): String {
    val (divisor, suffix) = when {
        count >= 1_000_000 -> 1_000_000L to "M"
        count >= 1_000 -> 1_000L to "k"
        else -> return count.toString()
    }
    val whole = count / divisor
    val tenth = count % divisor * 10 / divisor
    return if (tenth == 0L || whole >= 100) "$whole$suffix" else "$whole.$tenth$suffix"
}
