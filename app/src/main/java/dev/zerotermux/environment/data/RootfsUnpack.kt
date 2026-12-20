package dev.zerotermux.environment.data

import android.util.Log
import com.github.luben.zstd.ZstdInputStream
import dev.zerotermux.environment.RootfsSource
import dev.zerotermux.environment.UnpackFailure
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermission
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.CancellationException
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.tukaani.xz.XZInputStream

/**
 * Unpacks a catalog rootfs archive into a staging directory, following the plugin package's
 * safety rules — every written path must stay inside the root — with the one documented
 * difference that symbolic links are allowed as long as their targets also stay inside the
 * root (doc/runtime.md; merged-/usr distributions cannot work without them). The archive's
 * declared [RootfsSource.format] decides which subtree of the tar is the rootfs; anything else
 * in the archive is ignored.
 */
internal object RootfsUnpack {
    private const val TAG = "RootfsUnpack"

    sealed interface Result {
        /** [files] regular files were written. */
        data class Success(val files: Int) : Result

        /**
         * The archive cannot become the rootfs: [kind] is the failure kind, [entry] the
         * member being processed when the failure is entry-scoped, [message] the underlying
         * error text. Callers log the whole result so logcat names the kind and the member.
         */
        data class Failure(
            val kind: UnpackFailure,
            val entry: String? = null,
            val message: String? = null,
        ) : Result
    }

    /**
     * The archive's structure says a member cannot be written inside the root; the
     * exception message names the rule that refused it so the failure log says why.
     */
    private class UnsafeArchive(reason: String) : Exception(reason)

    /** A member declares more data than the archive holds; the package is damaged. */
    private class TruncatedArchive : Exception("member data ended before its declared size")

    /**
     * A hard link member deferred until every regular file exists. [member] is the raw
     * archive name for failure reporting, [rel] its rootfs-relative path, [archiveTarget]
     * the member it points at and [entry] the member itself for mode and ownership.
     */
    private class PendingHardlink(
        val member: String,
        val rel: String,
        val archiveTarget: String,
        val entry: TarArchiveEntry,
    )

    /** Streams [input] — one compressed archive's byte source — into a tar reader;
     *  null means unsupported compression. */
    private fun tarStream(input: InputStream, compression: String): TarArchiveInputStream? {
        val raw = input.buffered()
        val inflated = try {
            when (compression) {
                "none" -> raw
                "gz", "gzip" -> GZIPInputStream(raw)
                "xz" -> XZInputStream(raw)
                "zst", "zstd" -> ZstdInputStream(raw)
                "bz2", "bzip2" -> BZip2CompressorInputStream(raw)
                else -> {
                    raw.close()
                    return null
                }
            }
        } catch (e: IOException) {
            raw.close()
            throw e
        }
        return TarArchiveInputStream(BufferedInputStream(inflated), Charsets.UTF_8.name())
    }

    /**
     * Extracts the rootfs part of [archive] into [staging], which must not exist yet or be
     * empty; [onBytes] receives the running count of uncompressed file bytes written.
     * [maxUnpackedBytes] caps the total file bytes written — a corrupt or hostile archive
     * cannot fill the device.
     * [finalRoot] is the directory the unpacked tree's paths resolve under once the install
     * finishes (the staging directory is renamed into it, or its subtrees move under it):
     * hard-link groups are written in PRoot's link2symlink on-disk shape, whose symlink
     * texts are absolute host paths, so they must spell the rootfs's final location —
     * canonicalized, since both engines resolve the rootfs argument the same way.
     * When [ownershipFile] is given, the entries whose tar owner or special mode bits differ
     * from plain root:root rwx are recorded there as JSON for the chroot ownership restore
     * (doc/runtime.md); other runtimes pass null and skip the file.
     * [guestRoot] is the guest-absolute path the unpacked tree stands for — "/" for a
     * distro rootfs, [dev.zerotermux.runtime.TERMUX_FILES] for a Termux backup restore —
     * so absolute symlink targets inside that prefix resolve into the tree while ones
     * outside it stay verbatim host paths.
     */
    fun unpack(
        archive: File,
        staging: File,
        finalRoot: File,
        source: RootfsSource,
        ownershipFile: File? = null,
        maxUnpackedBytes: Long = MAX_UNPACKED_BYTES,
        onBytes: (Long) -> Unit = {},
        guestRoot: String = "/",
    ): Result {
        val input = try {
            archive.inputStream()
        } catch (e: IOException) {
            return if (e.isNoSpace()) {
                Result.Failure(UnpackFailure.NoSpace)
            } else {
                Result.Failure(UnpackFailure.Io, message = e.message ?: "io")
            }
        }
        return unpackStream(input, staging, finalRoot, source, ownershipFile, maxUnpackedBytes, onBytes, guestRoot)
    }

    /**
     * The stream variant of [unpack] for archives that never touch disk — the environment
     * clone pipes the export packer straight in. [stream] must carry exactly one compressed
     * archive in [source]'s [RootfsSource.compression]; it is closed with the tar reader,
     * so the writer's end sees EOF once extraction ends.
     */
    fun unpackStream(
        stream: InputStream,
        staging: File,
        finalRoot: File,
        source: RootfsSource,
        ownershipFile: File? = null,
        maxUnpackedBytes: Long = MAX_UNPACKED_BYTES,
        onBytes: (Long) -> Unit = {},
        guestRoot: String = "/",
    ): Result {
        val tar = try {
            tarStream(stream, source.compression)
        } catch (e: IOException) {
            return if (e.isNoSpace()) {
                Result.Failure(UnpackFailure.NoSpace)
            } else {
                Result.Failure(UnpackFailure.Io, message = e.message ?: "io")
            }
        } catch (e: Exception) {
            return Result.Failure(UnpackFailure.Malformed, message = e.message ?: e.javaClass.simpleName)
        } ?: return Result.Failure(UnpackFailure.Unsupported)
        return try {
            extract(
                tar, staging.toPath().toAbsolutePath().normalize(), finalRoot,
                source, guestRoot, ownershipFile, onBytes, maxUnpackedBytes,
            )
        } finally {
            try {
                tar.close()
            } catch (e: IOException) {
                Log.w(TAG, "Failed to close tar stream", e)
            }
        }
    }

    private fun extract(
        tar: TarArchiveInputStream,
        root: Path,
        finalRoot: File,
        source: RootfsSource,
        guestRoot: String,
        ownershipFile: File?,
        onBytes: (Long) -> Unit,
        maxUnpackedBytes: Long,
    ): Result {
        // The member being processed; every failure reports it so a bad archive names its
        // culprit. Null between members: a header the reader rejects has no name to give.
        var currentEntry: String? = null
        return try {
            Files.createDirectories(root)
            var files = 0
            var written = 0L
            // Backup archives hide the distro under home/<name>/; the prefix comes from the
            // archive's own inspection (os-release, launcher scripts) and is carried on the
            // source, never guessed from directory order.
            val fixedPrefix = when (source.format) {
                "rootfs-tar" -> ""
                "zerotermux-rootfs" -> "rootfs/"
                "zerotermux-backup" -> source.entryPrefix?.let(::backupPrefix) ?: return Result.Failure(UnpackFailure.Unsupported)
                else -> return Result.Failure(UnpackFailure.Unsupported)
            }
            val hardlinks = mutableListOf<PendingHardlink>()
            val dirModes = mutableListOf<Pair<Path, Int>>()
            val ownership = mutableListOf<ChrootOwnership.Entry>()
            var entry = tar.nextEntry
            while (entry != null) {
                currentEntry = entry.name
                val name = normalizeEntryName(entry.name)
                val rel = underPrefix(name, fixedPrefix)
                if (rel != null && rel.isNotEmpty()) {
                    val target = safeChild(root, rel)
                    when {
                        entry.isDirectory -> {
                            Files.createDirectories(target)
                            entry.mode?.let { dirModes += target to it }
                            recordOwnership(ownership, rel, entry)
                        }
                        entry.isSymbolicLink -> writeLink(root, target, entry.linkName, guestRoot)
                        entry.isLink ->
                            hardlinks += PendingHardlink(entry.name, rel, entry.linkName ?: "", entry)
                        // Device nodes and fifos have no place in a userspace rootfs; writing
                        // them as regular files would only create misleading empty paths.
                        entry.isCharacterDevice() || entry.isBlockDevice() || entry.isFIFO() -> Unit
                        else -> {
                            // The declared size is what writeFile reads, so checking it here caps
                            // the total before a single oversized member can fill the disk.
                            if (entry.size > maxUnpackedBytes - written) {
                                return Result.Failure(
                                    UnpackFailure.TooLarge, entry.name,
                                    "unpacked archive exceeds the size limit",
                                )
                            }
                            Files.createDirectories(target.parent)
                            written += writeFile(tar, target, entry.size)
                            entry.mode?.let { applyMode(target, it) }
                            files++
                            onBytes(written)
                            recordOwnership(ownership, rel, entry)
                        }
                    }
                }
                currentEntry = null
                entry = tar.nextEntry
            }
            // A tar skeleton with no files is not a rootfs either.
            if (files == 0) return Result.Failure(UnpackFailure.Unsupported)
            // Hard links cannot be created under /data (SELinux refuses link(2) for the
            // app), so they land in the on-disk shape PRoot's --link2symlink produces
            // for guest-side link(2) calls: every name of the group a symlink to a
            // shared indirection ".l2s.<name><SSSS>", the indirection a symlink to the
            // data file ".l2s.<name><SSSS>.<count>" whose count suffix is the number of
            // names, and the data file itself beside them. The link texts are absolute
            // host paths, spelled against the rootfs's canonical final location —
            // PRoot realpaths its -r argument and chroot-ng resolves its rootfs through
            // /proc/self/fd, so the texts must match that spelling to resolve.
            if (hardlinks.isNotEmpty()) {
                val linkRoot = finalRoot.canonicalFile.toPath()
                val pendingByRel = hardlinks.associateBy { it.rel }
                // Every member path, so a chain name a member itself occupies is skipped
                // when a group picks its ".l2s." slot — the same reservation PRoot's
                // is_name_of_chain makes for links it writes.
                val memberPaths = hardlinks.mapTo(HashSet()) { root.resolve(it.rel).normalize() }
                // linkName is an archive member path, so it maps through the same prefix
                // rule as entry names; a member that is itself a hard link continues the
                // chain until the member holding the content.
                val groups = LinkedHashMap<String, MutableList<PendingHardlink>>()
                for (pending in hardlinks) {
                    currentEntry = pending.member
                    var dataRel = mapArchiveName(pending.archiveTarget, fixedPrefix)
                        ?: throw UnsafeArchive(
                            "hard link target is outside the rootfs subtree: ${pending.archiveTarget}",
                        )
                    val seen = mutableSetOf<String>()
                    while (true) {
                        val hop = pendingByRel[dataRel] ?: break
                        val next = mapArchiveName(hop.archiveTarget, fixedPrefix)
                            ?: throw UnsafeArchive(
                                "hard link target is outside the rootfs subtree: ${hop.archiveTarget}",
                            )
                        if (!seen.add(next)) {
                            throw UnsafeArchive("hard link chain loops at $dataRel")
                        }
                        dataRel = next
                    }
                    groups.getOrPut(dataRel) { mutableListOf() } += pending
                }
                for ((dataRel, members) in groups) {
                    currentEntry = members.first().member
                    val dataPath = safeChild(root, dataRel)
                    if (Files.isSymbolicLink(dataPath)) {
                        // link(2) on a symlink links the link itself; PRoot copies the
                        // link text, so the member becomes a link resolving to the same
                        // guest path the target link does.
                        val resolved = dataPath.parent
                            .resolve(Files.readSymbolicLink(dataPath)).normalize()
                        for (pending in members) {
                            currentEntry = pending.member
                            val link = safeChild(root, pending.rel)
                            Files.createDirectories(link.parent)
                            Files.deleteIfExists(link)
                            val stored = link.parent.relativize(resolved)
                                .toString().replace('\\', '/').ifEmpty { "." }
                            Files.createSymbolicLink(link, Paths.get(stored))
                            recordOwnership(ownership, pending.rel, pending.entry)
                        }
                    } else if (Files.isRegularFile(dataPath, LinkOption.NOFOLLOW_LINKS)) {
                        val base = dataRel.substringAfterLast('/')
                        val dirRel = dataRel.substringBeforeLast('/', "")
                        val count = members.size + 1
                        val slot = (1..9999).firstOrNull { s ->
                            val suffix = s.toString().padStart(4, '0')
                            val ind = (if (dirRel.isEmpty()) "" else "$dirRel/") +
                                ".l2s.$base$suffix"
                            val backing = "$ind.${count.toString().padStart(4, '0')}"
                            val indPath = root.resolve(ind).normalize()
                            val backingPath = root.resolve(backing).normalize()
                            indPath !in memberPaths && backingPath !in memberPaths &&
                                !Files.exists(indPath, LinkOption.NOFOLLOW_LINKS) &&
                                !Files.exists(backingPath, LinkOption.NOFOLLOW_LINKS)
                        } ?: throw UnsafeArchive("no free .l2s slot for hard link group: $dataRel")
                        val indRel = (if (dirRel.isEmpty()) "" else "$dirRel/") +
                            ".l2s.$base${slot.toString().padStart(4, '0')}"
                        val backingRel = "$indRel.${count.toString().padStart(4, '0')}"
                        val indDisk = root.resolve(indRel).normalize()
                        val backingDisk = root.resolve(backingRel).normalize()
                        // Absolute host paths under the rootfs's final location: after the
                        // staging rename these are exactly where the files land.
                        val indFinal = linkRoot.resolve(indRel).toString()
                        val backingFinal = linkRoot.resolve(backingRel).toString()
                        // The data file moves to its ".l2s." name; every member name —
                        // the content holder's own included — becomes a symlink to the
                        // indirection, which points at the data file.
                        Files.move(dataPath, backingDisk)
                        Files.createSymbolicLink(indDisk, Paths.get(backingFinal))
                        Files.createSymbolicLink(dataPath, Paths.get(indFinal))
                        for (pending in members) {
                            currentEntry = pending.member
                            val link = safeChild(root, pending.rel)
                            Files.createDirectories(link.parent)
                            Files.deleteIfExists(link)
                            Files.createSymbolicLink(link, Paths.get(indFinal))
                            recordOwnership(ownership, pending.rel, pending.entry)
                        }
                        // The backing file carries the group's owner and mode; the names
                        // are links whose own metadata only lstat can see.
                        recordOwnership(ownership, backingRel, members.first().entry)
                    } else {
                        throw UnsafeArchive("hard link target is not a regular file: $dataRel")
                    }
                }
                currentEntry = null
            }
            for ((dir, mode) in dirModes) applyMode(dir, mode or OWNER_RWX_MODE)
            ensureMountPoints(root, ownership)
            if (ownershipFile != null) {
                ownershipFile.parentFile?.mkdirs()
                ownershipFile.writeText(ChrootOwnership.manifestJson(ownership))
            }
            Result.Success(files)
        } catch (e: CancellationException) {
            // The progress callback's checkActive lands here; a cancelled install is not an
            // archive verdict and must not be recorded as a deterministic failure.
            throw e
        } catch (e: UnsafeArchive) {
            Result.Failure(UnpackFailure.Unsafe, currentEntry, e.message)
        } catch (e: TruncatedArchive) {
            Result.Failure(UnpackFailure.Malformed, currentEntry, e.message)
        } catch (e: IOException) {
            if (e.isNoSpace()) {
                Result.Failure(UnpackFailure.NoSpace, currentEntry)
            } else {
                Result.Failure(UnpackFailure.Io, currentEntry, e.message ?: "io")
            }
        } catch (e: Exception) {
            // Header damage and invalid paths surface as runtime exceptions; like an Unsafe
            // verdict they mean this archive cannot become the rootfs — deterministically.
            Result.Failure(UnpackFailure.Malformed, currentEntry, e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * Links and hard links share their target's inode, so only real directories and files
     * are recorded; an entry joins the manifest only when its owner or special mode bits
     * differ from the plain root:root rwx the unpacker writes.
     */
    private fun recordOwnership(
        ownership: MutableList<ChrootOwnership.Entry>,
        rel: String,
        entry: TarArchiveEntry,
    ) {
        val uid = entry.userId
        val gid = entry.groupId
        val mode = entry.mode?.and(0xFFF) ?: 0
        if (uid != 0 || gid != 0 || mode and 0b111_000_000_000 != 0) {
            ownership += ChrootOwnership.Entry(rel, uid, gid, mode)
        }
    }

    /** [name] with [prefix] removed, or null when the member sits outside that subtree. */
    private fun underPrefix(name: String, prefix: String): String? =
        name.takeIf { it.startsWith(prefix) }?.removePrefix(prefix)

    /** The archive member name a hard link points at, mapped into rootfs-relative form. */
    private fun mapArchiveName(raw: String, prefix: String): String? =
        underPrefix(normalizeEntryName(raw), prefix)?.ifEmpty { null }

    /**
     * The inspected embedded-distro path as a member prefix: no leading or trailing slash,
     * no "." or ".." segments — anything else is not a subtree of this archive.
     */
    private fun backupPrefix(pathInArchive: String): String? {
        val trimmed = pathInArchive.trim('/')
        // The empty prefix is a termux-backup tar whose members sit at the archive root.
        if (trimmed.isEmpty()) return ""
        if (trimmed.split('/').any { it.isEmpty() || it == "." || it == ".." }) {
            return null
        }
        return "$trimmed/"
    }

    /**
     * The member name with a leading "./" run removed and the trailing slash of directory
     * entries trimmed. Absolute paths are refused outright: they name the host's root, not a
     * place inside the package. A backslash is an ordinary filename character on Android —
     * nothing treats it as a separator — so names like systemd's
     * `system-systemd\x2dcryptsetup.slice` stay literal; the '/'-segment checks in
     * [safeChild] still guard every traversal.
     */
    private fun normalizeEntryName(raw: String): String {
        var name = raw
        while (name.startsWith("./")) name = name.substring(2)
        // "./" and "." name the archive root itself; callers skip the empty result like any
        // member outside the declared subtree.
        if (name.isEmpty() || name == ".") return ""
        if (name.startsWith("/")) throw UnsafeArchive("absolute member path: $name")
        return name.trimEnd('/')
    }

    /**
     * The file [rel] names inside [root]; "." , ".." and empty segments are refused, matching
     * the plugin package rules, and the resolved path must stay under [root].
     *
     * No directory on the way may be a symlink the archive created earlier: the checks here
     * and in [writeLink] work on the path text, which only matches the disk while every parent
     * is a real directory. Through a link such as "d -> ." a later "d/l -> ../x" would pass the
     * text check yet point outside [root]. Real rootfs archives never place members under a
     * symlinked directory, and an existing symlink at the target itself is replaced, not
     * followed.
     */
    private fun safeChild(root: Path, rel: String): Path {
        val segments = rel.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) {
            throw UnsafeArchive("member path has a dot or empty segment: $rel")
        }
        val resolved = root.resolve(rel).normalize()
        if (!resolved.startsWith(root)) {
            throw UnsafeArchive("member path resolves outside the root: $rel")
        }
        var parent = resolved.parent
        while (parent != root) {
            if (Files.isSymbolicLink(parent)) {
                throw UnsafeArchive("member path crosses a symlinked directory: $rel")
            }
            parent = parent.parent
        }
        return resolved
    }

    /**
     * A symlink is stored as a path relative to its own directory, resolved the way the guest
     * resolves it: an absolute target names a guest path, a relative one is taken from the
     * link's directory, and ".." never climbs above the guest root. Mapping that guest path
     * back under [root] keeps the stored link inside on the host even when the archive's own
     * resolution would escape — inside the guest the link behaves exactly as written.
     *
     * [guestRoot] is the guest-absolute path [root] stands for: "/" for a distro rootfs,
     * the com.termux files dir for a Termux backup restore. Termux archives spell in-prefix
     * links absolute ("/data/data/com.termux/files/usr/bin/nano"), which the generic rule
     * would re-anchor under a staging path that does not exist; inside [guestRoot] the
     * target maps into the tree as usual, while an absolute target outside it
     * ("/system/bin/sh") is a host path the guest reaches through its binds and is stored
     * verbatim — re-anchoring it would leave a dangling link.
     */
    private fun writeLink(root: Path, link: Path, rawTarget: String?, guestRoot: String) {
        val target = rawTarget?.takeIf { it.isNotBlank() }
            ?: throw UnsafeArchive("symlink has an empty target")
        // Only archives exported while an engine could leak the spelling —
        // ep.1 and earlier — can carry a .l2s link target spelled as the
        // source environment's host-absolute backing path
        // (".../environments/<id>/rootfs/<guest path>"): inside that environment
        // it named a file in its own rootfs, so here it names the same guest
        // path under this rootfs — re-anchored, never left pointing into the
        // other environment's files.
        val guestTarget = SOURCE_ROOTFS_TARGET.find(target)
            ?.let { "/${it.groupValues[1]}" } ?: target
        // The link's directory inside the guest: root-relative, so "bin/sh -> busybox"
        // resolves against bin/ and not against the root itself.
        val guestDir = root.relativize(link.parent).toString().replace('\\', '/')
        val guestBase = guestRoot.trimEnd('/').ifEmpty { "/" }
        val guestPath = when {
            guestTarget.startsWith("/") -> {
                // The normalized absolute guest path decides prefix membership: a
                // ".." that climbs out of the guest root lands outside it, not inside.
                val abs = "/" + normalizeGuestPath(guestTarget.removePrefix("/"))
                when {
                    guestBase == "/" -> abs.removePrefix("/")
                    abs == guestBase -> ""
                    abs.startsWith("$guestBase/") -> abs.removePrefix("$guestBase/")
                    else -> {
                        Files.deleteIfExists(link)
                        Files.createSymbolicLink(link, Paths.get(abs))
                        return
                    }
                }
            }
            guestDir.isEmpty() -> guestTarget
            else -> "$guestDir/$guestTarget"
        }
        val resolved = root.resolve(normalizeGuestPath(guestPath)).normalize()
        if (!resolved.startsWith(root)) {
            throw UnsafeArchive("symlink target resolves outside the root")
        }
        val stored = link.parent.relativize(resolved).toString().replace('\\', '/')
            .ifEmpty { "." }
        Files.deleteIfExists(link)
        Files.createSymbolicLink(link, Paths.get(stored))
    }

    /**
     * [path] as the guest resolves it: "." and empty segments drop and ".." pops a segment but
     * never climbs above "/". A backslash is literal here for the same reason it is in member
     * names.
     */
    private fun normalizeGuestPath(path: String): String {
        val segments = mutableListOf<String>()
        path.split('/').forEach { segment ->
            when (segment) {
                "", "." -> Unit
                ".." -> if (segments.isNotEmpty()) segments.removeAt(segments.lastIndex)
                else -> segments += segment
            }
        }
        return segments.joinToString("/")
    }

    private fun writeFile(tar: TarArchiveInputStream, target: Path, size: Long): Long {
        if (Files.isSymbolicLink(target)) Files.delete(target)
        var written = 0L
        FileOutputStream(target.toFile()).use { out ->
            val buffer = ByteArray(64 * 1024)
            while (written < size) {
                val read = tar.read(buffer, 0, minOf(buffer.size.toLong(), size - written).toInt())
                if (read < 0) throw TruncatedArchive()
                out.write(buffer, 0, read)
                written += read
            }
        }
        return written
    }

    /**
     * Directories always keep owner rwx so archives with read-only directories (e.g. 0555
     * on openSUSE or Fedora) stay writable for setup and removable without changing ownership.
     */
    private const val OWNER_RWX_MODE = 0b111_000_000

    /** Owner, group and other rwx bits from the tar mode; setuid bits cannot be expressed. */
    private fun applyMode(path: Path, mode: Int) {
        val perms = mutableSetOf<PosixFilePermission>()
        fun add(flag: Int, vararg p: PosixFilePermission) {
            if (mode and flag != 0) perms += p
        }
        add(0b100_000_000, PosixFilePermission.OWNER_READ)
        add(0b010_000_000, PosixFilePermission.OWNER_WRITE)
        add(0b001_000_000, PosixFilePermission.OWNER_EXECUTE)
        add(0b000_100_000, PosixFilePermission.GROUP_READ)
        add(0b000_010_000, PosixFilePermission.GROUP_WRITE)
        add(0b000_001_000, PosixFilePermission.GROUP_EXECUTE)
        add(0b000_000_100, PosixFilePermission.OTHERS_READ)
        add(0b000_000_010, PosixFilePermission.OTHERS_WRITE)
        add(0b000_000_001, PosixFilePermission.OTHERS_EXECUTE)
        if (perms.isNotEmpty()) Files.setPosixFilePermissions(path, perms)
    }

    /**
     * Top-level directories every rootfs needs as mount points even when its archive leaves
     * them out: exports keep them unpacked because they are pseudo-filesystems or host
     * binds on the device side, yet PRoot's binds and ruri's mounts still need the
     * directories inside the rootfs (doc/runtime.md). Whatever already sits at the path —
     * a directory or a symlink — is left alone.
     */
    private fun ensureMountPoints(root: Path, ownership: MutableList<ChrootOwnership.Entry>) {
        MOUNT_POINT_DIRS.forEach { name ->
            val dir = root.resolve(name)
            if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return@forEach
            Files.createDirectory(dir)
            if (name == "tmp") {
                // PosixFilePermissions cannot express the sticky bit: the directory lands
                // 0777 and the manifest records 01777, so the chroot ownership restore adds
                // the bit on first start like it does for the archive's own special modes.
                applyMode(dir, 0b111_111_111)
                ownership += ChrootOwnership.Entry(name, 0, 0, 0b001_111_111_111)
            } else {
                applyMode(dir, 0b111_101_101)
            }
        }
    }

    private fun IOException.isNoSpace(): Boolean =
        message?.contains("ENOSPC") == true || message?.contains("No space", ignoreCase = true) == true

    /** Unpacked rootfs images stay far below this; the cap only stops runaway archives. */
    private const val MAX_UNPACKED_BYTES = 8L * 1024 * 1024 * 1024

    /** The pseudo-filesystem and scratch mounts a rootfs must have directories for. */
    private val MOUNT_POINT_DIRS = listOf("proc", "sys", "dev", "run", "tmp")

    /**
     * A host path into some environment's rootfs, as a leaked .l2s link target spells
     * it; group 1 is the guest path inside that rootfs. Current exports name link
     * targets in guest paths, so this shape only shows up in packages written
     * while an engine could leak the spelling, which still import correctly.
     */
    private val SOURCE_ROOTFS_TARGET = Regex("""^.*/environments/\d+/rootfs/(.+)$""")
}
