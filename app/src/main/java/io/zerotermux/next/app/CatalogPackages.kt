package io.zerotermux.next.app

import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.text.intl.Locale
import io.zerotermux.next.catalog.CatalogState
import io.zerotermux.next.catalog.CatalogOrigin
import io.zerotermux.next.catalog.RootfsFormat
import io.zerotermux.next.catalog.RootfsItem
import io.zerotermux.next.common.stringResource
import io.zerotermux.next.environment.CatalogRootfs
import io.zerotermux.next.environment.Distribution
import io.zerotermux.next.environment.DistributionPackage
import io.zerotermux.next.environment.PackageOrigin
import io.zerotermux.next.environment.RootfsSource
import io.zerotermux.next.environment.data.distributionCatalog
import io.zerotermux.next.plugins.LocalizedText

/**
 * Maps download-site catalog entries onto what the creation page lists. The catalog's own
 * types stay in catalog/; the environment model gets plain [RootfsSource] and
 * [CatalogRootfs] values, and example packages keep their null source so they never download.
 */

/** Android ABI names mapped to the architecture ids catalogs use (linuxcontainers naming). */
private val CATALOG_ARCH = mapOf(
    "arm64-v8a" to "arm64",
    "x86_64" to "amd64",
)

/** The architecture ids this device's ABIs correspond to; items outside them are not offered. */
internal fun catalogDeviceArches(): Set<String> =
    Build.SUPPORTED_ABIS.mapNotNull { CATALOG_ARCH[it] }.toSet()

/** en/zh catalog text picks the app's locale; anything non-Chinese reads English. */
@Composable
private fun LocalizedText.localized(): String {
    val language = Locale.current.language
    return if (language.startsWith("zh")) zh ?: en else en
}

/** The icon bucket a catalog `distribution` id falls into; unknown ids share the generic one. */
internal fun catalogBucket(distribution: String): Distribution = when (distribution.lowercase()) {
    "debian" -> Distribution.Debian
    "ubuntu" -> Distribution.Ubuntu
    "alpine" -> Distribution.Alpine
    "termux" -> Distribution.Termux
    else -> Distribution.Other
}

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
 * One list row for a real catalog item, or null when none of its declared architectures match
 * this device. [deviceArches] holds catalog-style arch ids from [catalogDeviceArches].
 */
@Composable
internal fun RootfsItem.toCatalogRootfs(deviceArches: Set<String>): CatalogRootfs? {
    if (arch.none { it in deviceArches }) return null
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
)

/**
 * The creation page's package list: real catalog rootfs items this device can run, plus the
 * prototype's example packages only while example data is on — the same boundary the example
 * environments follow, since examples never download.
 */
@Composable
internal fun environmentCatalog(state: CatalogState, includeExamples: Boolean): List<CatalogRootfs> {
    val deviceArches = remember { catalogDeviceArches() }
    val real = (state as? CatalogState.Ready)?.catalog?.items
        ?.filterIsInstance<RootfsItem>()
        ?.mapNotNull { it.toCatalogRootfs(deviceArches) }
        .orEmpty()
    val examples = if (includeExamples) {
        distributionCatalog(Build.SUPPORTED_ABIS.toList()).map { it.toCatalogRootfs() }
    } else {
        emptyList()
    }
    return real + examples
}
