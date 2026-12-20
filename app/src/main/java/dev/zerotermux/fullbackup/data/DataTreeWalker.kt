package dev.zerotermux.fullbackup.data

import dev.zerotermux.fullbackup.FullBackupEntry
import dev.zerotermux.fullbackup.FullBackupEntryType
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission

/** What a scan found: sizes for the manifest and progress, and the subtrees plain reads cannot take. */
internal class TreeScan(
    val entries: Int,
    /** Bytes of regular file content, counting each hard-linked inode once. */
    val bytes: Long,
    /** Paths relative to the walked root of the subtrees owned by someone else; each must be read through su. */
    val suRoots: List<String>,
    /** Sockets, devices and pipes found outside [suRoots]: runtime objects the program re-creates. */
    val skipped: Int,
)

/**
 * Walks an app-owned tree with the app's own permissions. Entries owned by another uid (files
 * root created inside the data directory) cannot be read reliably and keep their owner only
 * through su, so each becomes a [TreeScan.suRoots] entry and is left to the su reader instead of
 * being walked. Hard links are detected by device and inode: the first name carries the content
 * and later names become [FullBackupEntryType.Hardlink] entries, so the restore links them again.
 *
 * @param ownerUid when set, an entry with any other owner is a su root; null for shared storage,
 * where every file already reads as the app's.
 * @param exclude relative paths (`files/x`) to leave out of the package.
 */
internal class DataTreeWalker(
    private val stat: StatSource,
    private val ownerUid: Int?,
    private val prefix: String,
    private val exclude: (String) -> Boolean = { false },
) {
    fun scan(root: Path): TreeScan {
        var entries = 0
        var bytes = 0L
        var skipped = 0
        val suRoots = ArrayList<String>()
        walk(root, suRoots, onSkip = { skipped++ }) { entry ->
            entries++
            bytes += entry.size
        }
        return TreeScan(entries, bytes, suRoots, skipped)
    }

    /**
     * The entries in a stable order, parents before children. Content is opened lazily, one file
     * at a time, so nothing but the directory being listed is held in memory.
     */
    fun entries(root: Path): Sequence<FullBackupEntry> =
        walkIterator(root, ArrayList(), onSkip = {}).asSequence()

    private fun walk(
        root: Path,
        suRoots: MutableList<String>,
        onSkip: () -> Unit,
        visit: (FullBackupEntry) -> Unit,
    ) {
        val iterator = walkIterator(root, suRoots, onSkip)
        while (iterator.hasNext()) visit(iterator.next())
    }

    private fun walkIterator(root: Path, suRoots: MutableList<String>, onSkip: () -> Unit): Iterator<FullBackupEntry> =
        object : Iterator<FullBackupEntry> {
            /** A directory being walked; [restore] is the mode to put back once its children are done. */
            private inner class Frame(val rel: String, val children: Iterator<String>, val path: Path?, val restore: Int?)

            private val stack = ArrayDeque<Frame>()
            private val firstNames = HashMap<Pair<Long, Long>, String>()
            private var next: FullBackupEntry? = null

            init {
                stack.addLast(Frame("", listChildren(root).iterator(), null, null))
            }

            override fun hasNext(): Boolean {
                if (next == null) next = advance()
                return next != null
            }

            override fun next(): FullBackupEntry {
                if (!hasNext()) throw NoSuchElementException()
                return next!!.also { next = null }
            }

            private fun advance(): FullBackupEntry? {
                while (stack.isNotEmpty()) {
                    val frame = stack.last()
                    val parentRel = frame.rel
                    val children = frame.children
                    if (!children.hasNext()) {
                        stack.removeLast()
                        if (frame.restore != null && frame.path != null) restoreMode(frame.path, frame.restore)
                        continue
                    }
                    val name = children.next()
                    val rel = if (parentRel.isEmpty()) name else "$parentRel/$name"
                    if (exclude(rel)) continue
                    val path = root.resolve(rel)
                    val st = stat.lstat(path)
                    if (ownerUid != null && st.uid != ownerUid) {
                        suRoots += rel
                        continue
                    }
                    val archivePath = prefix + rel
                    when (st.kind) {
                        StatKind.Directory -> {
                            // PRoot leaves 000 directories the app owns; the owner bits are added for the walk and put back.
                            val opened = st.mode and OWNER_RWX != OWNER_RWX
                            if (opened) restoreMode(path, st.mode or OWNER_RWX)
                            stack.addLast(Frame(rel, listChildren(path).iterator(), path, if (opened) st.mode else null))
                            return FullBackupEntry(
                                path = archivePath,
                                type = FullBackupEntryType.Directory,
                                mode = st.mode,
                                uid = st.uid,
                                gid = st.gid,
                                modifiedSeconds = st.modifiedSeconds.coerceAtLeast(0),
                            )
                        }
                        StatKind.File -> {
                            if (st.links > 1) {
                                val key = st.device to st.inode
                                val first = firstNames[key]
                                if (first != null) {
                                    return FullBackupEntry(
                                        path = archivePath,
                                        type = FullBackupEntryType.Hardlink,
                                        mode = st.mode,
                                        uid = st.uid,
                                        gid = st.gid,
                                        modifiedSeconds = st.modifiedSeconds.coerceAtLeast(0),
                                        linkTarget = first,
                                    )
                                }
                                firstNames[key] = archivePath
                            }
                            return FullBackupEntry(
                                path = archivePath,
                                type = FullBackupEntryType.File,
                                mode = st.mode,
                                uid = st.uid,
                                gid = st.gid,
                                modifiedSeconds = st.modifiedSeconds.coerceAtLeast(0),
                                size = st.size,
                                open = { openReadable(path, st.mode) },
                            )
                        }
                        StatKind.Symlink -> {
                            return FullBackupEntry(
                                path = archivePath,
                                type = FullBackupEntryType.Symlink,
                                mode = st.mode,
                                uid = st.uid,
                                gid = st.gid,
                                modifiedSeconds = st.modifiedSeconds.coerceAtLeast(0),
                                linkTarget = Files.readSymbolicLink(path).toString(),
                            )
                        }
                        // Runtime objects the program re-creates; only a tree read through su carries pipes and devices.
                        else -> onSkip()
                    }
                }
                return null
            }
        }

    private fun listChildren(directory: Path): List<String> {
        val names = directory.toFile().list() ?: throw IOException("cannot list $directory")
        names.sort()
        return names.asList()
    }

    /**
     * Opens a file for reading. A file the app owns can have had its read bit removed (PRoot
     * keeps 000 placeholders); the bit is added for the read and put back when the stream closes.
     */
    private fun openReadable(path: Path, mode: Int): InputStream {
        if (mode and READ_OWNER != 0) return Files.newInputStream(path)
        val file: File = path.toFile()
        if (!file.setReadable(true, true)) throw IOException("cannot read $path")
        val input = try {
            Files.newInputStream(path)
        } catch (e: IOException) {
            restoreMode(path, mode)
            throw e
        }
        return object : InputStream() {
            override fun read(): Int = input.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = input.read(b, off, len)
            override fun close() {
                try {
                    input.close()
                } finally {
                    restoreMode(path, mode)
                }
            }
        }
    }

    private fun restoreMode(path: Path, mode: Int) {
        val all = PosixFilePermission.values()
        // PosixFilePermission.values() runs OWNER_READ..OTHERS_EXECUTE, the order of the mode bits.
        Files.setPosixFilePermissions(path, all.filterIndexed { i, _ -> mode and (0x100 ushr i) != 0 }.toSet())
    }

    private companion object {
        const val READ_OWNER = 0x100
        const val OWNER_RWX = 0x1C0
    }
}
