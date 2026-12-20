package dev.zerotermux.runtime.data

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import dev.zerotermux.runtime.RuntimePaths
import java.io.File

/**
 * The [RuntimePaths] every launch builder needs, built from the app's own directories.
 * PRoot's and chroot-ng's scratch directories are created here because the engines expect
 * them to exist; chroot-ng's must be private to the app (mode 0700) — the framework makes
 * the files directory itself 0771, which chroot-ng rejects as a temp parent.
 */
internal fun runtimePaths(context: Context): RuntimePaths {
    val filesDir = context.filesDir
    // Every launch binds the plugin helper library from this directory, and Termux sessions
    // the su and am scripts; stage them first.
    ZtLib.install(context)
    TermuxSu.install(context)
    TermuxAm.install(context)
    val prootTemp = File(filesDir, "proot-tmp").apply { mkdirs() }
    val chrootNgTemp = File(filesDir, "cng-tmp").apply {
        mkdirs()
        try {
            Os.chmod(path, OsConstants.S_IRWXU)
        } catch (e: ErrnoException) {
            Log.w("RuntimeContext", "failed to chmod $path to 0700", e)
        }
    }
    return RuntimePaths(
        nativeLibraryDir = context.applicationInfo.nativeLibraryDir,
        filesDir = filesDir.path,
        prootTempDir = prootTemp.path,
        chrootNgTempDir = chrootNgTemp.path,
        suPath = findSuPath(),
        environment = System.getenv(),
    )
}

/**
 * Re-resolves su on the app's current PATH, falling back to fixed Magisk locations.
 * KernelSU's su "exists" only for uids the manager has authorized, and that answer can
 * change while the app runs — a grant in the manager, a uid change after reinstall —
 * so anything gating on root must resolve it again instead of keeping the first answer.
 */
internal fun findSuPath(): String? =
    resolveSuPath(System.getenv("PATH").orEmpty()) { it.isFile }

/**
 * Resolves `su` by searching [path] first and then [FALLBACK_SU_PATHS].
 * Keeping [path] ahead of `/debug_ramdisk/su` preserves standard shell resolution
 * (including KernelSU sucompat hooks and PATH-injected Magisk) and only uses
 * `/debug_ramdisk/su` when Magisk places `su` outside the app's `PATH`.
 */
internal fun resolveSuPath(path: String, accepts: (File) -> Boolean): String? =
    findOnPath("su", path, accepts)
        ?: FALLBACK_SU_PATHS.map(::File).firstOrNull(accepts)?.path

private val FALLBACK_SU_PATHS = listOf("/debug_ramdisk/su")

/**
 * The first [name] in the colon-separated [path] that [accepts] accepts, as a shell
 * would pick it; null when no directory has one. The predicate sees [File] objects
 * only — for su it is `isFile`, the stat(2) check KernelSU's sucompat hooks rewrite
 * for allow-listed uids, so discovery agrees with what execve will actually run.
 * `canExecute` cannot be used: it goes through access(2), which on modern kernels
 * is faccessat2 — a syscall KernelSU does not hook — and would hide su on exactly
 * the devices that have it.
 */
internal fun findOnPath(name: String, path: String, accepts: (File) -> Boolean): String? =
    path.split(':')
        .filter { it.isNotEmpty() }
        .map { File(it, name) }
        .firstOrNull(accepts)
        ?.path
