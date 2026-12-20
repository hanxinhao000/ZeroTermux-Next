package dev.zerotermux.fullbackup.data

import dev.zerotermux.fullbackup.FullBackupEntryType
import dev.zerotermux.fullbackup.FullBackupFailure
import dev.zerotermux.fullbackup.FullBackupException
import dev.zerotermux.fullbackup.FullBackupFormat
import dev.zerotermux.fullbackup.FullBackupHeader
import dev.zerotermux.fullbackup.FullBackupPaths
import dev.zerotermux.fullbackup.FullBackupRestoreSummary
import dev.zerotermux.fullbackup.FullBackupTrailer
import dev.zerotermux.fullbackup.readExactOrNull
import dev.zerotermux.fullbackup.readFullBackupPrefix
import dev.zerotermux.fullbackup.truncated
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.time.Instant

/**
 * Restores a full package into an empty staging directory. Nothing here touches the live data:
 * the caller swaps the staging directory in only after this returns, so a failure or a killed
 * process leaves the original data as it was.
 */
internal class FullBackupReader(private val currentAppVersion: String) {
    /** Reads only the header, so the UI can say which version a package needs before a passphrase. */
    fun inspect(input: InputStream): FullBackupHeader = readFullBackupPrefix(input, currentAppVersion).header

    fun restore(input: InputStream, passphrase: String, staging: Path): FullBackupRestoreSummary {
        val tree = TreeRestorer(staging)
        return restore(input, passphrase, object : EntrySink {
            override fun accept(header: TarHeader, tar: TarReader) = tree.restore(header, tar)
            override fun finish() = tree.finish()
        })
    }

    /**
     * Restores through [sink], which decides where each entry goes. [EntrySink.finish] runs
     * only after the trailer and checksum are verified, so a sink applies nothing final before then.
     * [onProgress] receives the uncompressed archive bytes read so far.
     */
    fun restore(
        input: InputStream,
        passphrase: String,
        sink: EntrySink,
        onProgress: (Long) -> Unit = {},
        /** Called when the last entry is read: from here the trailer, the checksum and the sink's own finishing remain. */
        onVerifying: () -> Unit = {},
    ): FullBackupRestoreSummary {
        val prefix = readFullBackupPrefix(input, currentAppVersion)
        val header = prefix.header
        val key = FullBackupCipher.deriveKey(passphrase, header.salt, header.iterations)
        val plain = ChunkDecryptor(input, key, header.noncePrefix, prefix.raw)
        val tapped = DigestingInputStream(plain, MessageDigest.getInstance("SHA-256"))
        val tar = TarReader(tapped)
        var entries = 0
        while (true) {
            val entry = tar.next() ?: break
            sink.accept(entry, tar)
            entries++
            onProgress(tapped.count)
        }
        onVerifying()
        val tarBytes = tapped.count
        val sha256 = tapped.digestHex()

        tapped.recording = false
        val lengthBytes = readExactOrNull(tapped, 4) ?: throw truncated("the package ends before its trailer")
        val trailerLength = ByteBuffer.wrap(lengthBytes).int
        if (trailerLength <= 0 || trailerLength > FullBackupFormat.MAX_JSON_BYTES) {
            throw FullBackupException(FullBackupFailure.Damaged, "the package trailer length is out of range")
        }
        val trailer = readExactOrNull(tapped, trailerLength) ?: throw truncated("the package ends inside its trailer")
        FullBackupTrailer.verify(trailer, sha256, entries, tarBytes)
        // Reading past the trailer must reach the final chunk and the end of the file.
        if (tapped.read() >= 0) {
            throw FullBackupException(FullBackupFailure.Damaged, "the package has data after its trailer")
        }
        sink.finish()
        return FullBackupRestoreSummary(header, entries, tarBytes)
    }
}

/** Receives each archive entry in order; [accept] must consume the entry's content from [TarReader]. */
internal interface EntrySink {
    fun accept(header: TarHeader, tar: TarReader)

    /** Called once after the whole archive verified. */
    fun finish()
}

/** Passes bytes through while folding the ones that belong to the tar stream into a digest. */
private class DigestingInputStream(
    private val source: InputStream,
    private val digest: MessageDigest,
) : InputStream() {
    var recording = true
    var count = 0L
        private set

    fun digestHex(): String = digest.digest().joinToString("") { "%02x".format(it) }

    override fun read(): Int {
        val b = source.read()
        if (b >= 0 && recording) {
            digest.update(b.toByte())
            count++
        }
        return b
    }

    override fun read(target: ByteArray, offset: Int, length: Int): Int {
        val n = source.read(target, offset, length)
        if (n > 0 && recording) {
            digest.update(target, offset, n)
            count += n
        }
        return n
    }
}

/**
 * Creates the entries under [root]. Every parent is checked for a symbolic link before anything
 * is written through it, so an earlier link entry cannot redirect a later file out of the tree.
 * Directory permissions and times are applied last, deepest first, so a read-only directory does
 * not block the files written into it.
 */
internal class TreeRestorer(private val root: Path) {
    private val directories = ArrayList<Pair<Path, TarHeader>>()
    private val links = ArrayList<LinkTime>()

    fun restore(header: TarHeader, tar: TarReader) {
        val isDirectory = header.type == TarFormat.TYPE_DIRECTORY
        val path = if (isDirectory) header.path.removeSuffix("/") else header.path
        val target = resolveParents(FullBackupPaths.segments(path))
        when (header.type) {
            TarFormat.TYPE_DIRECTORY -> {
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    if (!Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
                        throw duplicate(path)
                    }
                } else {
                    Files.createDirectory(target)
                }
                directories += target to header
            }
            TarFormat.TYPE_FILE -> {
                try {
                    Files.newOutputStream(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use {
                        tar.copyContent(header.size, it)
                    }
                } catch (e: FileAlreadyExistsException) {
                    throw FullBackupException(FullBackupFailure.Damaged, "the package lists $path twice", cause = e)
                }
                // The time first: setting it opens the path, which a mode-000 file would refuse.
                Files.setLastModifiedTime(target, FileTime.from(Instant.ofEpochSecond(header.modifiedSeconds)))
                Files.setPosixFilePermissions(target, permissions(header.mode))
            }
            TarFormat.TYPE_SYMLINK -> {
                val link = header.linkTarget
                if (link.isNullOrEmpty()) {
                    throw FullBackupException(FullBackupFailure.Damaged, "the symbolic link $path has no target")
                }
                Files.createSymbolicLink(target, Paths.get(link))
                links += LinkTime(path, header.modifiedSeconds)
            }
            TarFormat.TYPE_HARDLINK -> {
                val first = header.linkTarget
                if (first.isNullOrEmpty()) {
                    throw FullBackupException(FullBackupFailure.Damaged, "the hard link $path has no target")
                }
                // The first name was restored earlier in this tree; resolving it the same way
                // keeps a link from reaching a file outside the restore directory.
                val existing = resolveParents(FullBackupPaths.segments(first))
                if (!Files.isRegularFile(existing, LinkOption.NOFOLLOW_LINKS)) {
                    throw FullBackupException(FullBackupFailure.Damaged, "the hard link $path names a missing file")
                }
                Files.createLink(target, existing)
            }
            // A device or a named pipe can only be created by root; the router sends those
            // through su, so one reaching this plain restorer means the package is inconsistent.
            else -> throw FullBackupException(FullBackupFailure.Damaged, "$path needs root to restore")
        }
    }

    fun finish() {
        LinkTimes.apply(root, links)
        for ((path, header) in directories.asReversed()) {
            Files.setLastModifiedTime(path, FileTime.from(Instant.ofEpochSecond(header.modifiedSeconds)))
            Files.setPosixFilePermissions(path, permissions(header.mode))
        }
    }

    private fun resolveParents(segments: List<String>): Path {
        var current = root
        for (part in segments.dropLast(1)) {
            current = current.resolve(part)
            if (Files.isSymbolicLink(current)) {
                throw FullBackupException(FullBackupFailure.UnsafeEntry, "an entry passes through a symbolic link")
            }
            if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectory(current)
            } else if (!Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
                throw FullBackupException(FullBackupFailure.Damaged, "a parent of an entry is not a directory")
            }
        }
        return current.resolve(segments.last())
    }

    private fun duplicate(path: String) =
        FullBackupException(FullBackupFailure.Damaged, "the package lists $path twice")

    /**
     * Only the nine permission bits are applied. Set-id and sticky bits are dropped: a restored
     * file belongs to this app, and the sticky bit on a shared temp directory is re-set by the
     * runtime when the environment first starts.
     */
    private fun permissions(mode: Int): Set<PosixFilePermission> {
        val all = PosixFilePermission.values()
        // PosixFilePermission.values() is ordered OWNER_READ .. OTHERS_EXECUTE, matching the mode bits.
        return all.filterIndexed { index, _ -> mode and (0x100 ushr index) != 0 }.toSet()
    }
}
