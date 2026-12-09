package dev.zerotermux.environment.data

import dev.zerotermux.environment.LinuxEnvironment
import java.io.File

/**
 * The app-managed copies of backups picked through the document picker. They live under
 * filesDir, never cacheDir — installd may purge cache contents at any time, which is what
 * used to break large imports mid-flight. Every consumer claims its copy until done: a
 * distro install claims until the archive is staged into the environment's download slot,
 * a Termux restore claims until its job ends, and a copy two consumers share (a legacy
 * backup's distro plus Termux halves) is deleted when the last claim releases. [sweep]
 * collects what a killed process leaves behind.
 */
internal object PickedBackups {
    private const val DIR_NAME = "picked-backups"

    private val lock = Any()
    /** environment id -> picked copy path, claimed until the install stages the archive. */
    private val distroClaims = HashMap<Long, String>()
    /** environment id -> picked copy path a Termux restore is reading until its job ends. */
    private val termuxClaims = HashMap<Long, String>()

    fun dir(filesDir: File): File = File(filesDir, DIR_NAME)

    /** A file:// install claims its picked copy; retries re-claim the same path. */
    fun claimDistro(id: Long, file: File) {
        synchronized(lock) { distroClaims[id] = file.absolutePath }
    }

    /** A Termux restore claims its picked copy under the environment it restores into. */
    fun claimTermux(id: Long, file: File) {
        synchronized(lock) { termuxClaims[id] = file.absolutePath }
    }

    fun releaseDistro(filesDir: File, id: Long) {
        val path = synchronized(lock) { distroClaims.remove(id) } ?: return
        deleteIfUnclaimed(filesDir, path)
    }

    fun releaseTermux(filesDir: File, id: Long) {
        val path = synchronized(lock) { termuxClaims.remove(id) } ?: return
        deleteIfUnclaimed(filesDir, path)
    }

    /**
     * Whether distro install [id]'s claim is [file]'s only one. A copy a Termux
     * restore or another environment's install also claims must stay at its path
     * for them, so the archive is then copied into the download slot rather than
     * moved.
     */
    fun distroIsSoleClaimant(id: Long, file: File): Boolean = synchronized(lock) {
        val path = file.absolutePath
        distroClaims[id] == path &&
            path !in termuxClaims.values &&
            distroClaims.none { (claimId, claimPath) -> claimId != id && claimPath == path }
    }

    /**
     * Deletes every copy in [dir] that no claim and no environment record still needs. An
     * environment whose install has not staged its archive yet — including one a killed
     * process left interrupted — keeps its copy, because install() reads it again then.
     */
    fun sweep(filesDir: File, environments: List<LinuxEnvironment>) {
        val needed = HashSet<String>()
        environments.forEach { env ->
            val path = env.rootfs?.url
                ?.takeIf { it.startsWith(LOCAL_FILE_PREFIX) }
                ?.removePrefix(LOCAL_FILE_PREFIX)
                ?.let { File(it).absolutePath }
                ?: return@forEach
            val staged = installArchiveFile(filesDir, env.id).isFile ||
                rootfsReadyMarker(filesDir, env.id).isFile
            if (!staged) needed += path
        }
        synchronized(lock) {
            needed += distroClaims.values
            needed += termuxClaims.values
        }
        dir(filesDir).listFiles()?.forEach { file ->
            if (file.absolutePath !in needed) file.delete()
        }
    }

    /** Deletes [path] once no consumer claims it; only files inside the picked dir qualify. */
    private fun deleteIfUnclaimed(filesDir: File, path: String) {
        val claimed = synchronized(lock) {
            path in termuxClaims.values || path in distroClaims.values
        }
        if (claimed) return
        val file = File(path)
        if (file.parentFile == dir(filesDir)) file.delete()
    }
}
