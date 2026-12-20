package dev.zerotermux.environment.data

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * Restores the link2symlink groups a rootfs unpack or a PRoot/chroot-ng session left on disk
 * back into real hard links (doc/runtime.md). The app cannot link(2) under /data, so the
 * unpacker writes PRoot's `.l2s.` shape instead; a real chroot resolves none of those
 * absolute host paths, which leaves every grouped name dangling — dpkg's perl is the
 * canonical casualty. The chroot first-start su pass is the one place link(2) works, so
 * [plan] scans the tree and lists the operations that turn each group back into ordinary
 * hard links — every member name is re-linked onto the backing file's inode, then the
 * `.l2s.` indirection and backing names are removed — and [encode] writes them in the form
 * `ztroot relink` runs.
 *
 * The listed order keeps every intermediate state re-derivable, so a kill mid-script is
 * repaired by the next run's scan: members are linked while the backing file still exists,
 * the backing name is removed before the indirection, and the `.l2s.` names are only
 * removed after every member is a real link. A kill can therefore leave at most one
 * leftover form — a dangling indirection whose backing is gone and that no member still
 * points at — which is the only orphan the rescan cleans up; a backing file without its
 * indirection is never produced by this script, so none is removed.
 */
internal object ChrootHardlinks {

    /** `.l2s.<base><SSSS>.<CCCC>` — the backing data file's name shape. */
    private val BACKING_NAME = Regex("""^\.l2s\..+\.\d{4,}$""")

    /** `.l2s.<base><SSSS>` — the indirection's name shape (no ".CCCC" suffix). */
    private val INDIRECTION_NAME = Regex("""^\.l2s\..+\d{4}$""")

    /** One step of the restore, in the order `ztroot relink` runs them. */
    sealed interface Operation {
        /** [member] becomes a hard link to [backing], replacing what is there. */
        data class Link(val backing: Path, val member: Path) : Operation

        /** [path] is removed; it already being gone is fine. */
        data class Remove(val path: Path) : Operation
    }

    /** The `ztroot relink` list for [operations]: NUL-terminated letter and path fields. */
    fun encode(operations: List<Operation>): ByteArray {
        val out = ByteArrayOutputStream()
        fun field(text: String) {
            out.write(text.toByteArray(Charsets.UTF_8))
            out.write(0)
        }
        for (operation in operations) {
            when (operation) {
                is Operation.Link -> {
                    field("L")
                    field(operation.backing.toString())
                    field(operation.member.toString())
                }
                is Operation.Remove -> {
                    field("R")
                    field(operation.path.toString())
                }
            }
        }
        return out.toByteArray()
    }

    private class Indirection(
        val path: Path,
        val backing: Path,
        val key: String,
    )

    /**
     * Scans [rootfsDir] for link2symlink groups and returns the operations that restore
     * them, followed by removals of the dangling indirections a crashed earlier run
     * could leave. Every member symlink found is re-linked onto the backing file: the
     * ".CCCC" count suffix is PRoot's own bookkeeping and plays no part in the restore.
     * [mountPoints] are the canonical paths from the mount table: a mounted directory
     * holds another filesystem's files, so the scan does not enter it — an ln/rm line
     * aimed through a bind mount would rewrite files that are not the environment's.
     */
    fun plan(rootfsDir: File, mountPoints: Set<String> = procMountPoints()): List<Operation> {
        val root = rootfsDir.toPath().toAbsolutePath().normalize()
        val canonicalRoot = rootfsDir.canonicalFile.toPath()
        val indirections = mutableListOf<Indirection>()
        val dangling = mutableListOf<Pair<Path, String>>()
        val memberTargets = mutableMapOf<String, MutableList<Path>>()
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                // A path on the mount table is a mount point: what sits inside belongs to
                // the mounted filesystem. The real path resolves the spelling /proc/mounts
                // recorded, which can differ from the walked path's through symlinks; an
                // entry that cannot be resolved keeps the old descend behavior.
                val realDir = try {
                    dir.toRealPath().toString()
                } catch (_: IOException) {
                    null
                }
                if (dir != root && realDir in mountPoints) {
                    return FileVisitResult.SKIP_SUBTREE
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(path: Path, attrs: BasicFileAttributes): FileVisitResult {
                // The rootfs can hold entries the app may not inspect: ruri plants
                // absolute links like etc/mtab -> /proc/mounts as root, and SELinux
                // denies the app readlink on them. An entry that cannot be read cannot
                // be link2symlink machinery — it was never written by proot as this
                // uid — so it is skipped rather than failing the whole restore plan.
                try {
                    if (!Files.isSymbolicLink(path)) return FileVisitResult.CONTINUE
                    val target = Files.readSymbolicLink(path)
                    // Only absolute link texts can be link2symlink machinery; guest
                    // symlinks are stored relative and never match the ".l2s." names.
                    if (!target.isAbsolute) return FileVisitResult.CONTINUE
                    val name = target.fileName?.toString() ?: return FileVisitResult.CONTINUE
                    when {
                        isBackingName(name) -> {
                            // An indirection points at its backing file; the format
                            // keeps them in one directory, so the disk path is the
                            // indirection's sibling — verified as a real file below.
                            val backing = path.resolveSibling(name).normalize()
                            val key = canonicalKey(root, canonicalRoot, path)
                            if (Files.isRegularFile(backing, LinkOption.NOFOLLOW_LINKS)) {
                                indirections.add(Indirection(path, backing, key))
                            } else if (Files.isSymbolicLink(target)) {
                                // The target's name only looks like a backing name: a
                                // re-encoded group's indirection ends ".<digits>.<digits>"
                                // and matches the backing pattern, so its members land
                                // here too. A link whose target is itself a symlink is a
                                // member, not an orphan indirection — registering it keeps
                                // the group alive instead of deleting every name.
                                memberTargets.getOrPut(target.normalize().toString()) {
                                    mutableListOf()
                                }.add(path)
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
                } catch (_: IOException) {
                    // Unreadable entries cannot be app-written link2symlink links; skip them.
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(path: Path, exc: IOException): FileVisitResult =
                // An unreadable directory (root-owned 0700 after the ownership restore)
                // hides nothing this pass must see: link2symlink groups live in dirs the
                // unpacker or proot wrote, all app-readable. Skipping keeps the plan —
                // and the environment start it gates — honest instead of aborted.
                FileVisitResult.SKIP_SUBTREE
        })

        val operations = mutableListOf<Operation>()
        indirections.sortedBy { it.path.toString() }.forEach { ind ->
            memberTargets[ind.key].orEmpty().sortedBy { it.toString() }.forEach { member ->
                operations += Operation.Link(ind.backing, member)
            }
            // The backing name goes first: a kill between the two removals leaves only a
            // dangling indirection, the single leftover form the rescan cleans up.
            operations += Operation.Remove(ind.backing)
            operations += Operation.Remove(ind.path)
        }
        dangling.sortedBy { it.first.toString() }.forEach { (path, key) ->
            if (memberTargets[key].isNullOrEmpty()) operations += Operation.Remove(path)
        }
        return operations
    }

    /** The canonical absolute path members' link texts spell for indirection [path]. */
    private fun canonicalKey(root: Path, canonicalRoot: Path, path: Path): String =
        canonicalRoot.resolve(root.relativize(path)).normalize().toString()

    private fun isBackingName(name: String): Boolean = BACKING_NAME.matches(name)
    private fun isIndirectionName(name: String): Boolean = INDIRECTION_NAME.matches(name)
}
