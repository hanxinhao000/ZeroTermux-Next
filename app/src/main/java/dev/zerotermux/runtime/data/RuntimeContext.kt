package dev.zerotermux.runtime.data

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.core.content.pm.PackageInfoCompat
import dev.zerotermux.runtime.RuntimePaths
import dev.zerotermux.runtime.TermuxAppInfo
import java.io.File
import java.io.IOException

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
        termuxApp = termuxAppInfo(context),
    )
}

/** The Termux:API plugin's package, declared in the manifest's queries so its version is visible. */
private const val TERMUX_API_PACKAGE = "dev.zerotermux.api"

/** AOSP's PER_USER_RANGE: a uid is userId * this range plus the app id. */
private const val PER_USER_RANGE = 100_000

/**
 * What this process is, for the TERMUX_APP__* variables: the package manager's view of this
 * app, the process ids and the SELinux labels the kernel reports. The signing release and the
 * seInfo tag have no public API here, so those variables stay unset (see [TermuxAppInfo]).
 */
private fun termuxAppInfo(context: Context): TermuxAppInfo {
    val info = context.packageManager.getPackageInfo(context.packageName, 0)
    val application = context.applicationInfo
    return TermuxAppInfo(
        packageName = context.packageName,
        versionName = info.versionName.orEmpty(),
        versionCode = PackageInfoCompat.getLongVersionCode(info),
        pid = Os.getpid(),
        uid = application.uid,
        userId = application.uid / PER_USER_RANGE,
        targetSdk = application.targetSdkVersion,
        isDebuggable = (application.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0,
        apkPath = application.sourceDir,
        installedOnExternalStorage = (application.flags and ApplicationInfo.FLAG_EXTERNAL_STORAGE) != 0,
        apkRelease = null,
        seProcessContext = processSeLinuxContext(),
        seFileContext = fileSeLinuxContext(context.filesDir.path),
        seInfo = null,
        profileOwner = null,
        amSocketServerEnabled = true,
        apiVersionName = apiVersionName(context.packageManager),
    )
}

/** The Termux:API plugin's version when it is installed, otherwise null. */
private fun apiVersionName(packageManager: PackageManager): String? =
    try {
        packageManager.getPackageInfo(TERMUX_API_PACKAGE, 0).versionName
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

/** The label of this process, which the kernel reports in /proc; null when it cannot be read. */
private fun processSeLinuxContext(): String? =
    try {
        File("/proc/self/attr/current").readText().trimEnd('\u0000', '\n')
    } catch (e: IOException) {
        Log.w("RuntimeContext", "cannot read the process SELinux context", e)
        null
    }

/** The label on the files directory, from its security.selinux extended attribute; null when unreadable. */
private fun fileSeLinuxContext(path: String): String? =
    try {
        String(Os.getxattr(path, "security.selinux"), Charsets.UTF_8).trimEnd('\u0000', '\n')
    } catch (e: ErrnoException) {
        Log.w("RuntimeContext", "cannot read the SELinux label of $path", e)
        null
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
