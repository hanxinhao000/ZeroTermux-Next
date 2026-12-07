package io.zerotermux.next.environment.data

import io.zerotermux.next.R
import io.zerotermux.next.environment.Distribution
import io.zerotermux.next.environment.DistributionPackage
import io.zerotermux.next.environment.PackageOrigin
import io.zerotermux.next.environment.RuntimeKind

private val ALL_64_BIT = setOf("arm64-v8a", "x86_64")

/**
 * Prototype catalog: the three official images, community packages from several sharers, and one
 * 32-bit package that no current test device can run, so the architecture filter has work to do.
 */
private val PrototypeCatalog = listOf(
    DistributionPackage(
        "debian", Distribution.Debian, R.string.distro_debian, R.string.package_command_line,
        216, PackageOrigin.Official, abis = ALL_64_BIT,
    ),
    DistributionPackage(
        "ubuntu", Distribution.Ubuntu, R.string.distro_ubuntu, R.string.package_command_line,
        375, PackageOrigin.Official, abis = ALL_64_BIT,
    ),
    DistributionPackage(
        "alpine", Distribution.Alpine, R.string.distro_alpine, R.string.package_command_line,
        8, PackageOrigin.Official, abis = ALL_64_BIT,
    ),
    DistributionPackage(
        "debian-xfce", Distribution.Debian, R.string.package_debian_xfce, R.string.package_debian_xfce_summary,
        1240, PackageOrigin.Community, sharedBy = "lin-yu", abis = setOf("arm64-v8a"),
        // Declares PRoot only, so chroot-ng is offered but not selectable.
        runtimes = setOf(RuntimeKind.PRoot),
    ),
    DistributionPackage(
        "ubuntu-python", Distribution.Ubuntu, R.string.package_ubuntu_python, R.string.package_ubuntu_python_summary,
        690, PackageOrigin.Community, sharedBy = "Chen Mo", abis = ALL_64_BIT,
    ),
    DistributionPackage(
        "alpine-web", Distribution.Alpine, R.string.package_alpine_web, R.string.package_alpine_web_summary,
        42, PackageOrigin.Community, sharedBy = "serverless-cat", abis = ALL_64_BIT,
    ),
    DistributionPackage(
        "debian-armhf", Distribution.Debian, R.string.package_debian_armhf, R.string.package_debian_armhf_summary,
        180, PackageOrigin.Community, sharedBy = "old-phone", abis = setOf("armeabi-v7a"),
    ),
)

/** Packages this device can run; [deviceAbis] is Build.SUPPORTED_ABIS. */
internal fun distributionCatalog(deviceAbis: List<String>): List<DistributionPackage> =
    PrototypeCatalog.filter { pkg -> pkg.abis.any { it in deviceAbis } }
