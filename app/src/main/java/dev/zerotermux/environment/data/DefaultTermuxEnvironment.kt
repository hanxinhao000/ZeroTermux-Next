package dev.zerotermux.environment.data

import android.content.Context
import android.util.Log
import dev.zerotermux.common.writeFileAtomic
import dev.zerotermux.environment.LinuxEnvironment
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

private const val TAG = "DefaultTermuxEnvironment"

/** The directories the app's own files directory links to, named as the official Termux files directory names them. */
private val TERMUX_DEFAULT_LINKS = listOf("usr", "home", "apps")

/**
 * The default Termux environment (decision D5): the installed one whose session was opened last,
 * or, when there is no such record or it is gone, the earliest created installed one. Ids grow
 * with creation, so the lowest id is the earliest. Null when no Termux environment is installed.
 */
internal fun pickDefaultTermuxId(lastOpened: Long?, installed: Collection<Long>): Long? =
    if (lastOpened != null && lastOpened in installed) lastOpened else installed.minOrNull()

/**
 * The default Termux environment's id, read from the files directory: the last opened id is
 * written by each Termux launch, and "installed" means the prefix directory exists. Both come
 * from the filesystem so that launch code, which has no [Context], can use the same rule.
 */
internal fun defaultTermuxId(filesDir: File): Long? =
    pickDefaultTermuxId(lastOpenedTermuxId(filesDir), installedTermuxIds(filesDir))

/** The default Termux environment's record, or null when there is none or the records are unreadable. */
internal fun defaultTermuxEnvironment(context: Context): LinuxEnvironment? {
    val app = context.applicationContext
    val preferences = app.getSharedPreferences("environments", Context.MODE_PRIVATE)
    val records = (readEnvironmentRecords(preferences) as? EnvironmentRecords.Loaded)?.environments ?: return null
    val id = defaultTermuxId(app.filesDir) ?: return null
    return records.find { it.id == id }
}

/** The directory of the default Termux environment, or null when there is none. */
internal fun defaultTermuxEnvironmentDir(context: Context): File? {
    val filesDir = context.applicationContext.filesDir
    return defaultTermuxId(filesDir)?.let { termuxEnvDir(filesDir, it) }
}

/** Records [id] as the environment whose session was opened last. */
internal fun recordLastOpenedTermux(filesDir: File, id: Long) {
    writeFileAtomic(lastOpenedFile(filesDir), id.toString().toByteArray())
}

/**
 * Points the app's files directory at the default Termux environment: `files/usr`, `files/home`
 * and `files/apps` link into `environments/<id>/files/`, the places the official layout keeps them.
 * Plugins built against the official TermuxConstants look for these names under the app's own
 * files directory. The links are re-pointed on every Termux launch. Nothing is linked while no
 * Termux environment is installed.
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
            Log.w(TAG, "cannot link $name to the default Termux environment $id (${e.message})", e)
        }
    }
}

/** Ids of the environments whose prefix is installed; their directory names are the ids. */
private fun installedTermuxIds(filesDir: File): List<Long> =
    File(filesDir, "environments").listFiles()
        ?.filter { it.isDirectory && File(it, "files/usr").isDirectory }
        ?.mapNotNull { it.name.toLongOrNull() }
        ?: emptyList()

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
