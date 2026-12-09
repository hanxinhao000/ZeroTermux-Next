package dev.zerotermux.environment

/**
 * The one place an external distribution id becomes a [Distribution] bucket. The ids come
 * from the download catalog's `distribution` field, os-release `ID` (imported backups and
 * SSH hosts) and this app's own export manifest; the sets overlap without disagreeing, so a
 * single table serves all of them. os-release spells some ids differently (`arch`, `rocky`,
 * `void`, `opensuse-*`, `openEuler`) and Raspberry Pi OS reports `raspbian`; every openSUSE
 * id starts with `opensuse` and openEuler's capital E varies, so those two match loosely.
 * Returns null for ids with no bucket — each caller picks its own fallback: the catalog and
 * backup probe show [Distribution.Other], SSH hosts show the generic server icon.
 */
internal fun distributionOfId(id: String?): Distribution? {
    val normalized = id?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
    if (normalized.startsWith("opensuse")) return Distribution.OpenSuse
    return DISTRIBUTION_IDS[normalized]
}

private val DISTRIBUTION_IDS = mapOf(
    "debian" to Distribution.Debian,
    "raspbian" to Distribution.Debian,
    "ubuntu" to Distribution.Ubuntu,
    "alpine" to Distribution.Alpine,
    "kali" to Distribution.Kali,
    "arch" to Distribution.Arch,
    "archlinux" to Distribution.Arch,
    // Arch Linux ARM's os-release ID.
    "archarm" to Distribution.Arch,
    "fedora" to Distribution.Fedora,
    "rocky" to Distribution.Rocky,
    "rockylinux" to Distribution.Rocky,
    "openeuler" to Distribution.OpenEuler,
    "void" to Distribution.Void,
    "voidlinux" to Distribution.Void,
    "termux" to Distribution.Termux,
)
