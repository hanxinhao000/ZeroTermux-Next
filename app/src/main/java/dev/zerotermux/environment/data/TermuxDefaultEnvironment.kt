package dev.zerotermux.environment.data

import android.util.Log
import dev.zerotermux.common.writeFileAtomic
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
 * and `files/apps` link into `environments/<id>/files/`, the places the official layout keeps them.
 * Plugins built against the official TermuxConstants look for these names under the app's own
 * files directory. The default is the Termux environment whose session was opened last (decision
 * D5); the links are re-pointed on every Termux launch. Until a session has been opened, or when
 * the recorded environment is gone, the lowest-id installed environment stands in. Nothing is
 * linked while no Termux environment is installed.
 */
internal fun syncTermuxDefaultLinks(filesDir: File) {
    val id = defaultTermuxId(filesDir) ?: return
    val guestFiles = termuxFilesDir(filesDir, id)
    for (name in TERMUX_DEFAULT_LINKS) {
        val target = File(guestFiles, name)
        try {
            target.mkdirs()
            relinkDefault(File(filesDir, name), target)
        } catch (e: IOException) {
            // The links are a convenience for plugins; a failure must not stop the session.
            logWarn("cannot link $name to the default Termux environment $id (${e.message})", e)
        }
    }
}

/** The environment id recorded by the last opened session, if it is still installed; else the lowest installed id. */
private fun defaultTermuxId(filesDir: File): Long? {
    val installed = installedTermuxIds(filesDir)
    val recorded = lastOpenedTermuxId(filesDir)
    return if (recorded != null && recorded in installed) recorded else installed.minOrNull()
}

/** Ids of the environments whose prefix is installed; their directory names are the ids. */
private fun installedTermuxIds(filesDir: File): List<Long> =
    File(filesDir, "environments").listFiles()
        ?.filter { it.isDirectory && File(it, "files/usr").isDirectory }
        ?.mapNotNull { it.name.toLongOrNull() }
        ?: emptyList()

/** Records [id] as the environment whose session was opened last. */
internal fun recordLastOpenedTermux(filesDir: File, id: Long) {
    writeFileAtomic(lastOpenedFile(filesDir), id.toString().toByteArray())
}

private fun lastOpenedTermuxId(filesDir: File): Long? =
    lastOpenedFile(filesDir).takeIf { it.isFile }?.readText()?.trim()?.toLongOrNull()

private fun lastOpenedFile(filesDir: File): File = File(filesDir, "zerotermux/termux-last-opened")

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
