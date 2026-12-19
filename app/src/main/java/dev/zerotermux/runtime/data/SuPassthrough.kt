package dev.zerotermux.runtime.data

import java.io.File
import java.io.IOException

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
 * The paths a Termux session passes through PRoot: the built-in list plus the extra paths
 * of this environment. The extra paths live in the environment's own home so plugins can
 * add manager-specific su locations without the app knowing about them; a missing or
 * unreadable file, a comment and an invalid line are all skipped instead of failing the
 * session launch.
 */
internal fun suPassthroughPaths(termuxDir: String): List<String> =
    (BUILTIN_SU_PASSTHROUGH_PATHS + readSuPassthroughFile(suPassthroughFile(termuxDir))).distinct()

/** Host path of the file whose lines plugins add to the built-in su paths of this environment. */
internal fun suPassthroughFile(termuxDir: String): File =
    File(termuxDir, "home/.termux/su-passthrough")

private fun readSuPassthroughFile(file: File): List<String> {
    val lines = try {
        file.readLines()
    } catch (_: IOException) {
        return emptyList()
    }
    return lines
        .map { it.substringBefore('#').trim() }
        .filter(::isValidSuPassthroughPath)
        .distinct()
}
