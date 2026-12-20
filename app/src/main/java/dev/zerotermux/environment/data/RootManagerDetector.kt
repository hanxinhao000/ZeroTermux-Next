package dev.zerotermux.environment.data

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/** A known root manager: its package and the name shown to people (no package names on screen). */
internal data class KnownRootManager(
    val packageName: String,
    val displayName: String,
)

/**
 * Common root managers. Must match the `<package>` entries under `<queries>` in AndroidManifest.xml:
 * - KernelSU (`me.weishu.kernelsu`)
 * - KernelSU Next (`com.rifsxd.ksunext`)
 * - SukiSU-Nova / SukiSU-Ultra (`com.sukisu.nova`, `com.sukisu.ultra`)
 * - FinaSU (`me.yuki.fina`)
 * - APatch (`me.bmax.apatch`)
 * - Magisk (`com.topjohnwu.magisk`); a Magisk app hidden under a random package by older versions, or one already uninstalled, cannot be found by package name.
 */
/** Magisk's display name, as [detectRootManager] reports it; see [dev.zerotermux.runtime.data.TermuxSu.launcherEnv]. */
internal const val MAGISK_ROOT_MANAGER = "Magisk"

internal val KNOWN_ROOT_MANAGERS: List<KnownRootManager> = listOf(
    KnownRootManager("me.weishu.kernelsu", "KernelSU"),
    KnownRootManager("com.rifsxd.ksunext", "KernelSU Next"),
    KnownRootManager("com.sukisu.nova", "SukiSU"),
    KnownRootManager("com.sukisu.ultra", "SukiSU"),
    KnownRootManager("me.yuki.fina", "FinaSU"),
    KnownRootManager("me.bmax.apatch", "APatch"),
    KnownRootManager("com.topjohnwu.magisk", MAGISK_ROOT_MANAGER),
)

internal fun detectInstalledRootManager(isPackageInstalled: (String) -> Boolean): String? =
    KNOWN_ROOT_MANAGERS.firstOrNull { isPackageInstalled(it.packageName) }?.displayName

/** Looks up the known root managers through PackageManager; a missing package is the only expected failure. */
internal fun detectRootManager(context: Context): String? {
    val pm = context.packageManager
    return detectInstalledRootManager { packageName ->
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(packageName, 0)
            }
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }
}
