package dev.zerotermux.environment.data

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/** 已知 root 管理器的包名与用于界面的显示名称（不含包名等内部标识）。 */
internal data class KnownRootManager(
    val packageName: String,
    val displayName: String,
)

/**
 * 常见 root 管理器列表，必须与 AndroidManifest.xml `<queries>` 中的 `<package>` 保持一致：
 * - KernelSU (`me.weishu.kernelsu`)
 * - KernelSU Next (`com.rifsxd.ksunext`)
 * - SukiSU-Nova / SukiSU-Ultra (`com.sukisu.nova`, `com.sukisu.ultra`)
 * - FinaSU (`me.yuki.fina`)
 * - APatch (`me.bmax.apatch`)
 * - Magisk (`com.topjohnwu.magisk`)；若 Magisk 曾通过旧版隐藏重打包为随机包名或已卸载管理器，则无法通过包名识别。
 */
internal val KNOWN_ROOT_MANAGERS: List<KnownRootManager> = listOf(
    KnownRootManager("me.weishu.kernelsu", "KernelSU"),
    KnownRootManager("com.rifsxd.ksunext", "KernelSU Next"),
    KnownRootManager("com.sukisu.nova", "SukiSU"),
    KnownRootManager("com.sukisu.ultra", "SukiSU"),
    KnownRootManager("me.yuki.fina", "FinaSU"),
    KnownRootManager("me.bmax.apatch", "APatch"),
    KnownRootManager("com.topjohnwu.magisk", "Magisk"),
)

internal fun detectInstalledRootManager(isPackageInstalled: (String) -> Boolean): String? =
    KNOWN_ROOT_MANAGERS.firstOrNull { isPackageInstalled(it.packageName) }?.displayName

/** 通过 PackageManager 查询已安装的已知 root 管理器，只捕获 NameNotFoundException。 */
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
