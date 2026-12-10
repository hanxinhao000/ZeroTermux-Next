package dev.zerotermux.environment.data

import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.OsReleaseInfo
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.parseOsReleaseInfo
import java.io.File
import java.io.IOException

/**
 * The os-release identity of [environment], read once its files are really on disk:
 * `/etc/os-release` first, `/usr/lib/os-release` as the freedesktop fallback. Termux has no
 * os-release and reports [OsReleaseInfo.TERMUX]; an environment without a rootfs has nothing
 * to read and reports [OsReleaseInfo.EMPTY]. Null while the files are still missing — the
 * caller retries after the install finishes, which is the one-time fill, not a fallback.
 */
internal fun environmentOsRelease(filesDir: File, environment: LinuxEnvironment): OsReleaseInfo? {
    if (environment.runtime == RuntimeKind.Termux) return OsReleaseInfo.TERMUX
    if (environment.rootfs == null) return OsReleaseInfo.EMPTY
    if (!environmentFilesPresent(filesDir, environment)) return null
    val rootfs = environmentRootfsDir(filesDir, environment)
    // A present-but-unreadable file falls through like an absent one and ends at EMPTY,
    // which is the honest "could not be read" state — only IOException is caught so a
    // serious failure still propagates instead of posing as a missing os-release.
    val text = OS_RELEASE_PATHS.firstNotNullOfOrNull { relative ->
        File(rootfs, relative).takeIf { it.isFile }
            ?.let {
                try {
                    it.readText()
                } catch (e: IOException) {
                    null
                }
            }
    }
    return text?.let(::parseOsReleaseInfo) ?: OsReleaseInfo.EMPTY
}

/** The freedesktop os-release lookup order inside a rootfs. */
private val OS_RELEASE_PATHS = listOf("etc/os-release", "usr/lib/os-release")
