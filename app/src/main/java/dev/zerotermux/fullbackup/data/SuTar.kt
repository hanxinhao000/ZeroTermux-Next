package dev.zerotermux.fullbackup.data

import dev.zerotermux.fullbackup.FullBackupEntry
import dev.zerotermux.fullbackup.FullBackupEntryType
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Path
import java.util.Date
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants

/**
 * A tar stream the host's own `tar` writes while it runs as root. The caller closes it after the
 * last entry; [finish] reports a tar that exited with an error, which a short stream cannot show.
 */
internal interface SuArchive : Closeable {
    val input: InputStream

    /** Waits for tar and throws [IOException] with its error output when it failed. */
    fun finish()
}

/** Starts the root `tar` that reads the listed subtrees of [base]. */
internal interface SuArchiveSource {
    /** Bytes the subtrees hold, for progress; null when it could not be measured. */
    fun estimateBytes(base: Path, roots: List<String>): Long?

    /** Fails with [IOException] when a mount sits under a root, so a mounted tree is never packed. */
    fun open(base: Path, roots: List<String>): SuArchive
}

private val ROOTFS_ROOT = Regex("^files/environments/[^/]+/rootfs$")

/**
 * Whether a restored root-owned subtree keeps the owners the package recorded. Only a chroot
 * environment's rootfs does: its files belong to guest users. Anything else root wrote into the
 * app's own data goes back to the app.
 */
internal fun keepsRecordedOwner(root: String): Boolean = ROOTFS_ROOT.matches(root)

/** A root `tar -x` that writes into [base]; the stream is closed by [finish]. */
internal interface SuArchiveSink {
    val output: OutputStream

    /** Closes the stream, waits for tar and throws [IOException] with its error output when it failed. */
    fun finish()

    /** Stops tar and discards what it wrote; used when the restore is cancelled or fails. */
    fun abort()
}

internal interface SuArchiveSinkFactory {
    /** [roots] are the extracted subtrees, relative to [base], whose SELinux labels are set again after tar. */
    fun openSink(base: Path, roots: List<String>): SuArchiveSink

    /** Puts the modification times of the extracted symbolic links back; tar leaves them at the extraction time. */
    fun setLinkTimes(base: Path, links: List<LinkTime>)
}

/**
 * Converts the host `tar` output into package entries under [prefix]. toybox tar names long
 * paths with GNU or PAX records, which commons-compress reads. The content of each file is read
 * from [archive] when the writer asks for it, so the writer must consume an entry before the
 * next one is requested, which it does.
 */
internal fun readSuTar(archive: InputStream, prefix: String): Sequence<FullBackupEntry> = sequence {
    val tar = TarArchiveInputStream(archive, "UTF-8")
    while (true) {
        val entry = tar.nextEntry ?: break
        val name = entry.name.removePrefix("./").trimEnd('/')
        if (name.isEmpty() || name == ".") continue
        val path = prefix + name
        val mode = entry.mode and 0xFFF
        val uid = entry.longUserId.toInt()
        val gid = entry.longGroupId.toInt()
        val mtime = (entry.modTime.time / 1000).coerceAtLeast(0)
        when {
            entry.isDirectory -> yield(FullBackupEntry(path, FullBackupEntryType.Directory, mode, uid, gid, mtime))
            entry.isSymbolicLink -> yield(
                FullBackupEntry(path, FullBackupEntryType.Symlink, mode, uid, gid, mtime, linkTarget = entry.linkName),
            )
            entry.isLink -> yield(
                FullBackupEntry(
                    path, FullBackupEntryType.Hardlink, mode, uid, gid, mtime,
                    linkTarget = prefix + entry.linkName.removePrefix("./"),
                ),
            )
            entry.isCharacterDevice -> yield(
                FullBackupEntry(
                    path, FullBackupEntryType.CharDevice, mode, uid, gid, mtime,
                    deviceMajor = entry.devMajor, deviceMinor = entry.devMinor,
                ),
            )
            entry.isBlockDevice -> yield(
                FullBackupEntry(
                    path, FullBackupEntryType.BlockDevice, mode, uid, gid, mtime,
                    deviceMajor = entry.devMajor, deviceMinor = entry.devMinor,
                ),
            )
            entry.isFIFO -> yield(FullBackupEntry(path, FullBackupEntryType.Fifo, mode, uid, gid, mtime))
            entry.isFile -> yield(
                FullBackupEntry(
                    path, FullBackupEntryType.File, mode, uid, gid, mtime,
                    size = entry.size,
                    open = { NonClosing(tar) },
                ),
            )
            else -> throw IOException("tar produced an entry of an unsupported type: $name")
        }
    }
}

/** The stream of the current tar entry; closing it must not close the whole archive. */
private class NonClosing(private val source: InputStream) : InputStream() {
    override fun read(): Int = source.read()
    override fun read(b: ByteArray, off: Int, len: Int): Int = source.read(b, off, len)
    override fun close() = Unit
}

/** Writes entries into a root `tar -x` in the form toybox tar reads: GNU long names. */
internal class SuTarWriter(output: OutputStream) {
    /** The symbolic links written so far, for [SuArchiveSinkFactory.setLinkTimes]. */
    val links = ArrayList<LinkTime>()

    private val tar = TarArchiveOutputStream(output, "UTF-8").apply {
        setLongFileMode(TarArchiveOutputStream.LONGFILE_GNU)
        setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)
    }

    fun put(header: TarHeader, content: TarReader) {
        val type = header.type
        val name = header.path.removeSuffix("/")
        val entry = when (type) {
            TarFormat.TYPE_DIRECTORY -> TarArchiveEntry("$name/")
            TarFormat.TYPE_SYMLINK -> TarArchiveEntry(name, TarConstants.LF_SYMLINK).also { it.linkName = header.linkTarget }
            TarFormat.TYPE_HARDLINK -> TarArchiveEntry(name, TarConstants.LF_LINK).also { it.linkName = header.linkTarget }
            TarFormat.TYPE_CHAR -> TarArchiveEntry(name, TarConstants.LF_CHR).also {
                it.devMajor = header.deviceMajor
                it.devMinor = header.deviceMinor
            }
            TarFormat.TYPE_BLOCK -> TarArchiveEntry(name, TarConstants.LF_BLK).also {
                it.devMajor = header.deviceMajor
                it.devMinor = header.deviceMinor
            }
            TarFormat.TYPE_FIFO -> TarArchiveEntry(name, TarConstants.LF_FIFO)
            else -> TarArchiveEntry(name).also { it.size = header.size }
        }
        if (type == TarFormat.TYPE_SYMLINK) links += LinkTime(name, header.modifiedSeconds)
        entry.userId = header.uid
        entry.groupId = header.gid
        entry.mode = header.mode
        entry.modTime = Date(header.modifiedSeconds * 1000)
        tar.putArchiveEntry(entry)
        if (type == TarFormat.TYPE_FILE) content.copyContent(header.size, tar)
        tar.closeArchiveEntry()
    }

    /** Writes the end marker and flushes; the caller closes the process stream. */
    fun finish() {
        tar.finish()
        tar.flush()
    }
}
