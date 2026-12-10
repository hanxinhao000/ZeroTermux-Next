package dev.zerotermux.runtime.data

import android.content.Context
import android.system.Os
import android.system.OsConstants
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
    // Every launch binds the plugin helper library from this directory; stage it first.
    ZtLib.install(context)
    val prootTemp = File(filesDir, "proot-tmp").apply { mkdirs() }
    val chrootNgTemp = File(filesDir, "cng-tmp").apply {
        mkdirs()
        runCatching { Os.chmod(path, OsConstants.S_IRWXU) }
    }
    return RuntimePaths(
        nativeLibraryDir = context.applicationInfo.nativeLibraryDir,
        filesDir = filesDir.path,
        prootTempDir = prootTemp.path,
        chrootNgTempDir = chrootNgTemp.path,
        suPath = findOnPath("su", System.getenv("PATH").orEmpty()) { it.canExecute() },
    )
}

/**
 * The first [name] in the colon-separated [path] that [isExecutable] accepts, as a shell
 * would pick it; null when no directory has one.
 */
internal fun findOnPath(name: String, path: String, isExecutable: (File) -> Boolean): String? =
    path.split(':')
        .filter { it.isNotEmpty() }
        .map { File(it, name) }
        .firstOrNull(isExecutable)
        ?.path
