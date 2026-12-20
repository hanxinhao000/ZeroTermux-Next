package dev.zerotermux.environment.data

import android.util.Log
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

private const val TAG = "TermuxDefaultEnvironment"

private fun logWarn(message: String, error: Throwable? = null) {
    if (error == null) Log.w(TAG, message) else Log.w(TAG, message, error)
}

/** The directories the app's own files directory links to, named as the official Termux files directory names them. */
private val TERMUX_DEFAULT_LINKS = listOf("usr", "home", "apps")

/**
 * Points the app's files directory at the default Termux environment: `files/usr`, `files/home`
 * and `files/apps` link into `environments/<id>/`, the places the official layout keeps them.
 * Plugins built against the official TermuxConstants look for these names under the app's own
 * files directory. The default is the Termux environment created first, which is the one with
 * the lowest id; the links are re-pointed on every Termux launch, so they follow the default
 * when it changes. Nothing is linked while no Termux environment is installed.
 */
internal fun syncTermuxDefaultLinks(filesDir: File) {
    val id = lowestInstalledTermuxId(filesDir) ?: return
    val envDir = termuxEnvDir(filesDir, id)
    for (name in TERMUX_DEFAULT_LINKS) {
        val target = File(envDir, name)
        try {
            target.mkdirs()
            relinkDefault(File(filesDir, name), target)
        } catch (e: IOException) {
            // The links are a convenience for plugins; a failure must not stop the session.
            logWarn("cannot link $name to the default Termux environment $id (${e.message})", e)
        }
    }
}

/** The lowest id among the environments whose prefix is installed; their directory names are the ids. */
private fun lowestInstalledTermuxId(filesDir: File): Long? =
    File(filesDir, "environments").listFiles()
        ?.filter { it.isDirectory && File(it, "usr").isDirectory }
        ?.mapNotNull { it.name.toLongOrNull() }
        ?.minOrNull()

/**
 * Makes [link] a symbolic link to [target] through a temporary link and an atomic rename, so a
 * launch never sees the link missing; a link that already points there is left alone.
 */
private fun relinkDefault(link: File, target: File) {
    val path = link.toPath()
    if (Files.isSymbolicLink(path) && Files.readSymbolicLink(path) == target.toPath()) return
    link.parentFile?.mkdirs()
    val temporary = File(link.parentFile, ".${link.name}.link").toPath()
    Files.deleteIfExists(temporary)
    Files.createSymbolicLink(temporary, target.toPath())
    Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
}
