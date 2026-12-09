package dev.zerotermux.app

import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.ui.text.intl.Locale
import dev.zerotermux.catalog.CatalogState
import dev.zerotermux.catalog.CatalogOrigin
import dev.zerotermux.catalog.RootfsFormat
import dev.zerotermux.catalog.RootfsItem
import dev.zerotermux.common.stringResource
import dev.zerotermux.environment.CatalogRootfs
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.DistributionPackage
import dev.zerotermux.environment.PackageOrigin
import dev.zerotermux.environment.RootfsSource
import dev.zerotermux.environment.data.distributionCatalog
import dev.zerotermux.environment.distributionOfId
import dev.zerotermux.plugins.LocalizedText

/**
 * Maps download-site catalog entries onto what the creation page lists. The catalog's own
 * types stay in catalog/; the environment model gets plain [RootfsSource] and
 * [CatalogRootfs] values, and example packages keep their null source so they never download.
 */

/**
 * The catalog-style architecture id this arm64-only build corresponds to
 * (linuxcontainers naming); items not declaring it are not offered.
 */
private const val DEVICE_ARCH = "arm64"

/** en/zh catalog text picks the app's locale; anything non-Chinese reads English. */
@Composable
private fun LocalizedText.localized(): String {
    val language = Locale.current.language
    return if (language.startsWith("zh")) zh ?: en else en
}

/** The icon bucket a catalog `distribution` id falls into; unknown ids share the generic one. */
internal fun catalogBucket(distribution: String): Distribution =
    distributionOfId(distribution) ?: Distribution.Other

private fun RootfsFormat.catalogName(): String = when (this) {
    RootfsFormat.ZerotermuxBackup -> "zerotermux-backup"
    RootfsFormat.ZerotermuxRootfs -> "zerotermux-rootfs"
    RootfsFormat.RootfsTar -> "rootfs-tar"
}

/** What the installer downloads and unpacks; kept on the environment so installs resume. */
internal fun RootfsItem.toSource(): RootfsSource = RootfsSource(
    itemId = id,
    url = url,
    sha256 = sha256,
    size = size,
    chunkSize = chunks?.chunkSize,
    chunkSha256 = chunks?.sha256 ?: emptyList(),
    format = format.catalogName(),
    compression = compression,
    distribution = distribution,
    release = release,
    installedSize = installedSize,
)

/**
 * One list row for a real catalog item, or null when it declares no architecture this
 * arm64-only build can run.
 */
@Composable
internal fun RootfsItem.toCatalogRootfs(): CatalogRootfs? {
    if (DEVICE_ARCH !in arch) return null
    return CatalogRootfs(
        id = id,
        origin = when (origin) {
            CatalogOrigin.Official -> PackageOrigin.Official
            CatalogOrigin.Community -> PackageOrigin.Community
        },
        name = name.localized(),
        summary = summary.localized(),
        sharedBy = sharedBy,
        publishedAt = publishedAt,
        sizeBytes = size,
        installedSizeBytes = installedSize,
        arch = arch.toSet(),
        runtimes = runtimes,
        distribution = catalogBucket(distribution),
        recommended = recommended,
        source = toSource(),
    )
}

/** An example package becomes a row with resolved text and no download source. */
@Composable
internal fun DistributionPackage.toCatalogRootfs(): CatalogRootfs = CatalogRootfs(
    id = id,
    origin = when (origin) {
        PackageOrigin.Official -> PackageOrigin.Official
        PackageOrigin.Community -> PackageOrigin.Community
    },
    name = stringResource(name),
    summary = stringResource(summary),
    sharedBy = sharedBy,
    sizeBytes = sizeMb.toLong() * 1024 * 1024,
    installedSizeBytes = sizeMb.toLong() * 1024 * 1024,
    arch = abis,
    runtimes = runtimes,
    distribution = distribution,
    recommended = recommended,
)

/**
 * The package the first-run card recommends: the first entry the catalog flags, already limited
 * to ones this device can run. Null when nothing is flagged — the card then offers no install
 * button rather than a dead one.
 */
internal fun firstRunRecommendation(catalog: List<CatalogRootfs>): CatalogRootfs? =
    catalog.firstOrNull { it.recommended }

/**
 * The creation page's package list: real catalog rootfs items this device can run, plus the
 * prototype's example packages only while example data is on — the same boundary the example
 * environments follow, since examples never download.
 */
@Composable
internal fun environmentCatalog(state: CatalogState, includeExamples: Boolean): List<CatalogRootfs> {
    val real = (state as? CatalogState.Ready)?.catalog?.items
        ?.filterIsInstance<RootfsItem>()
        ?.mapNotNull { it.toCatalogRootfs() }
        .orEmpty()
    val examples = if (includeExamples) {
        distributionCatalog(Build.SUPPORTED_ABIS.toList()).map { it.toCatalogRootfs() }
    } else {
        emptyList()
    }
    return real + examples
}
