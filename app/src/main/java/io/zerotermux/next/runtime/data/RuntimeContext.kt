package io.zerotermux.next.runtime.data

import android.content.Context
import android.os.Build
import android.system.Os
import android.system.OsConstants
import io.zerotermux.next.runtime.RuntimePaths
import java.io.File

/**
 * The [RuntimePaths] every launch builder needs, built from the app's own directories.
 * PRoot's and chroot-ng's scratch directories are created here because the engines expect
 * them to exist; chroot-ng's must be private to the app (mode 0700) — the framework makes
 * the files directory itself 0771, which chroot-ng rejects as a temp parent.
 */
internal fun runtimePaths(context: Context): RuntimePaths {
    val filesDir = context.filesDir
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
        machine = runtimeMachine(Build.SUPPORTED_ABIS.firstOrNull()),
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

/** uname -m style name for a packaged ABI; anything unrecognized passes through verbatim. */
internal fun runtimeMachine(abi: String?): String = when (abi) {
    "arm64-v8a" -> "aarch64"
    "x86_64" -> "x86_64"
    "armeabi-v7a" -> "arm"
    "x86" -> "i686"
    else -> abi.orEmpty()
}

/** The termux-packages architecture name for this device's primary ABI, or null when unsupported. */
internal fun termuxAbi(abis: List<String>): String? = when (abis.firstOrNull()) {
    "arm64-v8a" -> "aarch64"
    "x86_64" -> "x86_64"
    else -> null
}
