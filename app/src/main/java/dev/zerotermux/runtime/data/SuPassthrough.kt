package dev.zerotermux.runtime.data

/** Environment variable PRoot reads for executable paths the kernel must resolve itself. */
internal const val PROOT_PASSTHROUGH_EXEC = "PROOT_PASSTHROUGH_EXEC"

/**
 * Su locations inside an Android-rooted device that Termux sessions pass through PRoot.
 * KernelSU exposes /system/bin/su only through its execve hook: opening it to read the
 * shebang or ELF header fails with ENOENT, so PRoot cannot run it. The list holds the
 * termux-tools su wrapper target and the su wrapper of the Magisk and APatch families;
 * it is always sent so su works without any setup or manager detection.
 */
internal val BUILTIN_SU_PASSTHROUGH_PATHS: List<String> = listOf(
    "/debug_ramdisk/su",
    "/sbin/su",
    "/system/sbin/su",
    "/system/bin/su",
    "/system/xbin/su",
    "/system_ext/bin/su",
    "/data/adb/ap/bin/su",
    "/su/bin/su",
    "/magisk/.core/bin/su",
)

/**
 * One entry of PROOT_PASSTHROUGH_EXEC: an absolute guest path without ':', whitespace or
 * control characters, because the list is joined with ':' and passed in the environment.
 */
internal fun isValidSuPassthroughPath(path: String): Boolean =
    path.startsWith("/") &&
        path.length > 1 &&
        path.none { it == ':' || it.isWhitespace() || it.isISOControl() }

/**
 * The paths a Termux session passes through PRoot: the built-in list plus the su the app
 * itself resolved ([suPath], from [findSuPath]). The app's own lookup covers managers whose
 * su sits outside the built-in list, so no per-environment configuration is needed. A path
 * that cannot be carried in the ':'-joined variable is dropped instead of failing the launch.
 */
internal fun suPassthroughPaths(suPath: String?): List<String> =
    (BUILTIN_SU_PASSTHROUGH_PATHS + listOfNotNull(suPath).filter(::isValidSuPassthroughPath)).distinct()
