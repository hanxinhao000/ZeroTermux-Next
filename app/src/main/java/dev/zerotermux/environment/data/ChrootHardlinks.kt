package dev.zerotermux.environment.data

import dev.zerotermux.runtime.data.ChrootLaunch
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * Restores the link2symlink groups a rootfs unpack or a PRoot/chroot-ng session left on disk
 * back into real hard links (doc/runtime.md). The app cannot link(2) under /data, so the
 * unpacker writes PRoot's `.l2s.` shape instead; a real chroot resolves none of those
 * absolute host paths, which leaves every grouped name dangling — dpkg's perl is the
 * canonical casualty. The chroot first-start su pass is the one place link(2) works, so
 * [plan] scans the tree and emits the shell lines that turn each group back into ordinary
 * hard links: every member name is re-linked onto the backing file's inode, then the
 * `.l2s.` indirection and backing names are removed.
 *
 * The emitted order keeps every intermediate state re-derivable, so a kill mid-script is
 * repaired by the next run's scan: members are linked while the backing file still exists,
 * and the `.l2s.` names are only removed after every member is a real link.
 */
internal object ChrootHardlinks {

    /** What [plan] produced: the script lines plus the groups it refused to touch. */
    data class Plan(val script: String, val skipped: List<String>)

    /** `.l2s.<base><SSSS>.<CCCC>` — the backing data file's name shape. */
    private val BACKING_NAME = Regex("""^\.l2s\..+\.\d{4,}$""")

    /** `.l2s.<base><SSSS>` — the indirection's name shape (no ".CCCC" suffix). */
    private val INDIRECTION_NAME = Regex("""^\.l2s\..+\d{4}$""")

    private class Indirection(
        val path: Path,
        val backing: Path,
        val count: Int,
        val key: String,
    )

    /**
     * Scans [rootfsDir] for link2symlink groups and returns the shell lines that restore
     * them, followed by lines removing `.l2s.` leftovers a crashed earlier run could leave
     * (an indirection whose backing is gone with no members left, or a backing file whose
     * indirection is gone). A group is only emitted when its member count matches the
     * count suffix — a mismatch means member discovery cannot be trusted, and the group
     * is reported in [Plan.skipped] rather than half-restored.
     */
    fun plan(rootfsDir: File): Plan {
        val root = rootfsDir.toPath().toAbsolutePath().normalize()
        val canonicalRoot = runCatching { rootfsDir.canonicalFile.toPath() }.getOrNull() ?: root
        val indirections = mutableListOf<Indirection>()
        val dangling = mutableListOf<Pair<Path, String>>()
        val memberTargets = mutableMapOf<String, MutableList<Path>>()
        val backingFiles = mutableSetOf<Path>()
        Files.walk(root).use { paths ->
            paths.forEach { path ->
                when {
                    Files.isSymbolicLink(path) -> {
                        val target = runCatching { Files.readSymbolicLink(path) }.getOrNull()
                            ?: return@forEach
                        // Only absolute link texts can be link2symlink machinery; guest
                        // symlinks are stored relative and never match the ".l2s." names.
                        if (!target.isAbsolute) return@forEach
                        val name = target.fileName?.toString() ?: return@forEach
                        when {
                            isBackingName(name) -> {
                                // An indirection points at its backing file; the format
                                // keeps them in one directory, so the disk path is the
                                // indirection's sibling — verified as a real file below.
                                val backing = path.resolveSibling(name).normalize()
                                val count = name.substringAfterLast('.').toIntOrNull()
                                    ?: return@forEach
                                val key = canonicalKey(root, canonicalRoot, path)
                                if (Files.isRegularFile(backing, LinkOption.NOFOLLOW_LINKS)) {
                                    indirections.add(Indirection(path, backing, count, key))
                                } else {
                                    dangling.add(path to key)
                                }
                            }
                            isIndirectionName(name) -> {
                                memberTargets.getOrPut(target.normalize().toString()) {
                                    mutableListOf()
                                }.add(path)
                            }
                        }
                    }
                    Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) &&
                        isBackingName(path.fileName.toString()) -> backingFiles.add(path)
                }
            }
        }

        val script = StringBuilder()
        val skipped = mutableListOf<String>()
        val consumedBackings = mutableSetOf<Path>()
        indirections.sortedBy { it.path.toString() }.forEach { ind ->
            val members = memberTargets[ind.key].orEmpty()
            if (members.size != ind.count) {
                skipped.add(root.relativize(ind.path).toString().replace('\\', '/'))
                return@forEach
            }
            members.sortedBy { it.toString() }.forEach { member ->
                script.append("ln -f ").append(quote(ind.backing))
                    .append(' ').append(quote(member)).append('\n')
            }
            script.append("rm -f ").append(quote(ind.path)).append('\n')
            script.append("rm -f ").append(quote(ind.backing)).append('\n')
            consumedBackings.add(ind.backing)
        }
        // Leftovers of a run killed between the rm's: they are unreferenced ".l2s." names,
        // so removing them is always safe — but only when no live indirection claims them.
        backingFiles.filter { it !in consumedBackings }
            .sortedBy { it.toString() }
            .forEach { backing ->
                val indirectionName = backing.fileName.toString().substringBeforeLast('.')
                if (!Files.isSymbolicLink(backing.resolveSibling(indirectionName))) {
                    script.append("rm -f ").append(quote(backing)).append('\n')
                }
            }
        dangling.sortedBy { it.first.toString() }.forEach { (path, key) ->
            if (memberTargets[key].isNullOrEmpty()) {
                script.append("rm -f ").append(quote(path)).append('\n')
            }
        }
        return Plan(script.toString(), skipped)
    }

    /** The canonical absolute path members' link texts spell for indirection [path]. */
    private fun canonicalKey(root: Path, canonicalRoot: Path, path: Path): String =
        canonicalRoot.resolve(root.relativize(path)).normalize().toString()

    private fun isBackingName(name: String): Boolean = BACKING_NAME.matches(name)
    private fun isIndirectionName(name: String): Boolean = INDIRECTION_NAME.matches(name)

    private fun quote(path: Path): String = ChrootLaunch.shellQuote(path.toString())
}
