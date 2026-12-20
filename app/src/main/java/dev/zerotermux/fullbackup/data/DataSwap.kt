package dev.zerotermux.fullbackup.data

import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** The directories one import works in under a storage root; each root keeps its own beside the data it replaces. */
internal class SwapRoot(
    /** The directory whose children are replaced: the app's data directory or `Android/data/<package>`. */
    val live: Path,
    /** Children that stay as they are: the system rebuilds them or the platform owns them (`lib`, `code_cache`). */
    val keep: Set<String> = emptySet(),
) {
    /** Everything the feature writes under [live]. It sits inside the replaced directory, so it is never replaced itself. */
    val control: Path = live.resolve(CONTROL_NAME)
    val staging: Path = control.resolve("staging")
    val old: Path = control.resolve("old")

    companion object {
        const val CONTROL_NAME = "full-backup"
    }
}

/**
 * Replaces the children of one or two storage roots with their staged copies. The switch runs at
 * the start of the next process, before any store or database is open, because nothing else can
 * replace `shared_prefs` and `databases` that a running process has loaded. It is driven by a
 * journal written only after the staged copy verified: with no journal there is nothing to switch
 * and the original data was never touched; with one the switch rolls forward, step by step, and
 * every step is safe to run again after a kill.
 */
internal class DataSwap(private val roots: List<SwapRoot>) {
    /** Names per root: staged children replace live ones; live children the package lacks are removed. */
    fun writeJournal() {
        val array = JSONArray()
        roots.forEachIndexed { index, root ->
            val staged = childNames(root.staging)
            val removed = childNames(root.live).filter { it !in staged && it !in root.keep && it != SwapRoot.CONTROL_NAME }
            val part = JSONObject()
                .put("root", index)
                .put("replace", JSONArray(staged.toList()))
                .put("remove", JSONArray(removed))
            array.put(part)
        }
        val journal = JSONObject().put("v", 1).put("parts", array)
        val file = roots[0].control.resolve(JOURNAL)
        Files.createDirectories(file.parent)
        val temp = file.resolveSibling("$JOURNAL.tmp")
        Files.write(temp, journal.toString().toByteArray(Charsets.UTF_8))
        atomicMove(temp, file)
    }

    fun hasJournal(): Boolean = Files.exists(roots[0].control.resolve(JOURNAL), LinkOption.NOFOLLOW_LINKS)

    /** Ends the journal once the caller has finished what depends on the switch (sealing the secrets again). */
    fun complete() {
        Files.deleteIfExists(roots[0].control.resolve(JOURNAL))
    }

    /**
     * Runs or resumes the switch. A root that [available] reports unreadable keeps its part in the
     * journal for the next start; the rest finish now. Returns whether every part is done; the journal
     * stays until [complete].
     */
    fun run(available: (Int) -> Boolean = { true }): Boolean {
        val file = roots[0].control.resolve(JOURNAL)
        val journal = try {
            JSONObject(String(Files.readAllBytes(file), Charsets.UTF_8))
        } catch (e: JSONException) {
            throw IOException("the switch journal is not readable", e)
        }
        val parts = journal.getJSONArray("parts")
        val remaining = JSONArray()
        for (i in 0 until parts.length()) {
            val part = parts.getJSONObject(i)
            val index = part.getInt("root")
            val root = roots.getOrNull(index)
            if (root == null || !available(index)) {
                remaining.put(part)
                continue
            }
            val replace = part.getJSONArray("replace").strings()
            val remove = part.getJSONArray("remove").strings()
            replace.forEach { replaceChild(root, it) }
            remove.forEach { removeChild(root, it) }
        }
        if (remaining.length() == 0) return true
        val rewritten = JSONObject().put("v", 1).put("parts", remaining)
        val temp = file.resolveSibling("$JOURNAL.tmp")
        Files.write(temp, rewritten.toString().toByteArray(Charsets.UTF_8))
        atomicMove(temp, file)
        return false
    }

    /**
     * One child. States after a kill: both present (not started), only staged (the old one is
     * already aside), neither (done). Each branch moves forward without needing the earlier ones.
     */
    private fun replaceChild(root: SwapRoot, name: String) {
        val live = root.live.resolve(name)
        val staged = root.staging.resolve(name)
        val old = root.old.resolve(name)
        if (!exists(staged)) return
        if (exists(live)) {
            Files.createDirectories(old.parent)
            if (exists(old)) throw IOException("an earlier switch left $old behind")
            atomicMove(live, old)
        }
        atomicMove(staged, live)
    }

    private fun removeChild(root: SwapRoot, name: String) {
        val live = root.live.resolve(name)
        if (!exists(live)) return
        val old = root.old.resolve(name)
        Files.createDirectories(old.parent)
        atomicMove(live, old)
    }

    private fun childNames(dir: Path): Set<String> =
        if (Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            dir.toFile().list()?.toSortedSet() ?: throw IOException("cannot list $dir")
        } else {
            emptySet()
        }

    private fun exists(path: Path) = Files.exists(path, LinkOption.NOFOLLOW_LINKS)

    private fun atomicMove(from: Path, to: Path) {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: AtomicMoveNotSupportedException) {
            throw IOException("$from and $to are on different file systems", e)
        }
    }

    private fun JSONArray.strings(): List<String> = (0 until length()).map { getString(it) }

    companion object {
        const val JOURNAL = "journal.json"

        /** Staging and old directories are the feature's own; they go after the switch or after a failed import. */
        fun scratch(root: SwapRoot): List<Path> = listOf(root.staging, root.old)
    }
}
