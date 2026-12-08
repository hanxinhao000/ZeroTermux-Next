package dev.zerotermux.environment

/** Who provides a catalog entry: the project itself, or a user whose upload maintainers reviewed. */
internal enum class PackageOrigin { Official, Community }

/**
 * One rootfs the "Download a distribution" list offers. [name] and [summary] are string resources
 * in the prototype; the real catalog carries them as text in both languages.
 */
internal data class DistributionPackage(
    val id: String,
    val distribution: Distribution,
    val name: Int,
    val summary: Int,
    val sizeMb: Int,
    val origin: PackageOrigin,
    /** The person who shared a community package; null for official ones. */
    val sharedBy: String? = null,
    /** Android ABI names the package runs on. */
    val abis: Set<String>,
    /** Runtimes the package declares it supports; null when it declares none, meaning all of them. */
    val runtimes: Set<RuntimeKind>? = null,
    /** The entry the first-run card recommends; at most one package should carry it. */
    val recommended: Boolean = false,
)
