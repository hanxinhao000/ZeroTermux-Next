package dev.zerotermux.environment.data

import android.content.Context
import android.os.Build
import android.os.Environment
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** One entry of `~/storage`: the link [name] and the absolute directory it points at. */
internal data class TermuxStorageLink(val name: String, val target: String)

/**
 * The links official `TermuxInstaller.setupStorageSymlinks` creates, in its order: the shared
 * root, the eight public media directories (audiobooks only where the platform has it), then
 * `external-N` and `media-N` for each app-specific directory the platform lists. A null entry
 * is a volume that is not mounted: it makes no link but keeps its index, like the official loop.
 */
internal fun termuxStorageLinks(
    shared: String,
    documents: String,
    downloads: String,
    dcim: String,
    pictures: String,
    music: String,
    movies: String,
    podcasts: String,
    audiobooks: String?,
    externalFilesDirs: List<String?>,
    mediaDirs: List<String?>,
): List<TermuxStorageLink> = buildList {
    add(TermuxStorageLink("shared", shared))
    add(TermuxStorageLink("documents", documents))
    add(TermuxStorageLink("downloads", downloads))
    add(TermuxStorageLink("dcim", dcim))
    add(TermuxStorageLink("pictures", pictures))
    add(TermuxStorageLink("music", music))
    add(TermuxStorageLink("movies", movies))
    add(TermuxStorageLink("podcasts", podcasts))
    if (audiobooks != null) add(TermuxStorageLink("audiobooks", audiobooks))
    externalFilesDirs.forEachIndexed { i, dir -> if (dir != null) add(TermuxStorageLink("external-$i", dir)) }
    mediaDirs.forEachIndexed { i, dir -> if (dir != null) add(TermuxStorageLink("media-$i", dir)) }
}

/** The links for this device, from the same platform calls the official app makes. */
@Suppress("DEPRECATION")
internal fun systemTermuxStorageLinks(context: Context): List<TermuxStorageLink> {
    fun public(type: String) = Environment.getExternalStoragePublicDirectory(type).absolutePath
    return termuxStorageLinks(
        shared = Environment.getExternalStorageDirectory().absolutePath,
        documents = public(Environment.DIRECTORY_DOCUMENTS),
        downloads = public(Environment.DIRECTORY_DOWNLOADS),
        dcim = public(Environment.DIRECTORY_DCIM),
        pictures = public(Environment.DIRECTORY_PICTURES),
        music = public(Environment.DIRECTORY_MUSIC),
        movies = public(Environment.DIRECTORY_MOVIES),
        podcasts = public(Environment.DIRECTORY_PODCASTS),
        audiobooks = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) public(Environment.DIRECTORY_AUDIOBOOKS) else null,
        externalFilesDirs = context.getExternalFilesDirs(null).map { it?.absolutePath },
        mediaDirs = context.externalMediaDirs.map { it?.absolutePath },
    )
}

internal sealed interface TermuxStorageResult {
    data object Done : TermuxStorageResult

    /** [reason] is for the log; the app shows nothing, the system settings screen was the feedback. */
    data class Failed(val reason: String) : TermuxStorageResult
}

/**
 * Empties [storageDir] (creating it when missing) and links every entry of [links] into it, the
 * way `termux-setup-storage` rebuilds `~/storage` each time. Entries are removed without
 * following symlinks: the old `shared` link points at the phone's real storage, and a
 * recursive delete through it would wipe the user's files.
 */
internal fun setupTermuxStorage(storageDir: File, links: List<TermuxStorageLink>): TermuxStorageResult {
    try {
        clearDirectory(storageDir)
        for (link in links) {
            Files.createSymbolicLink(File(storageDir, link.name).toPath(), File(link.target).toPath())
        }
    } catch (e: IOException) {
        return TermuxStorageResult.Failed(e.message ?: e.javaClass.simpleName)
    }
    return TermuxStorageResult.Done
}

/** Leaves [dir] an empty directory: a stray file or link in its place is replaced, children are deleted without following links. */
private fun clearDirectory(dir: File) {
    val path = dir.toPath()
    if (Files.isSymbolicLink(path) || (Files.exists(path, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))) {
        Files.delete(path)
    }
    if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
        Files.createDirectories(path)
        return
    }
    dir.listFiles()?.forEach { deleteWithoutFollowing(it) }
        ?: throw IOException("Cannot list ${dir.path}")
}

internal fun deleteWithoutFollowing(file: File) {
    val path = file.toPath()
    if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
        file.listFiles()?.forEach { deleteWithoutFollowing(it) }
    }
    Files.delete(path)
}

/**
 * Where `termux-setup-storage` (through the reload broadcast with the `storage` extra) asks the
 * foreground app to set up `~/storage` for one Termux environment. The request waits here for
 * the all-files grant, which only the activity can send the user to; [clear] ends it.
 */
internal object TermuxStorageRequests {
    private val pendingId = MutableStateFlow<Long?>(null)

    /** The environment whose storage is waiting to be set up, or null. */
    val pending: StateFlow<Long?> = pendingId

    fun request(environmentId: Long) {
        pendingId.value = environmentId
    }

    /** Ends the request only if it is still [environmentId]'s, so a newer one is not dropped. */
    fun clear(environmentId: Long) {
        pendingId.compareAndSet(environmentId, null)
    }
}
