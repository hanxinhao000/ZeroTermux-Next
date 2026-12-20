package dev.zerotermux.fullbackup.data

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

internal enum class StatKind { File, Directory, Symlink, Fifo, CharDevice, BlockDevice, Socket, Other }

/** What `lstat` says about one name, with the device numbers split the way tar stores them. */
internal data class FileStat(
    val kind: StatKind,
    /** Permission bits including set-id and sticky (0..07777). */
    val mode: Int,
    val uid: Int,
    val gid: Int,
    val size: Long,
    val modifiedSeconds: Long,
    val device: Long,
    val inode: Long,
    val links: Long,
    val deviceMajor: Int,
    val deviceMinor: Int,
)

/** Reads the metadata of a name without following a final symbolic link. */
internal interface StatSource {
    @Throws(IOException::class)
    fun lstat(path: Path): FileStat
}

/** The platform stat: Android's NIO has no `unix:` attribute view, so the app uses [Os.lstat]. */
internal object OsStatSource : StatSource {
    override fun lstat(path: Path): FileStat {
        val st = try {
            Os.lstat(path.toString())
        } catch (e: ErrnoException) {
            throw IOException("cannot stat $path: ${e.message}", e)
        }
        val kind = when {
            OsConstants.S_ISREG(st.st_mode) -> StatKind.File
            OsConstants.S_ISDIR(st.st_mode) -> StatKind.Directory
            OsConstants.S_ISLNK(st.st_mode) -> StatKind.Symlink
            OsConstants.S_ISFIFO(st.st_mode) -> StatKind.Fifo
            OsConstants.S_ISCHR(st.st_mode) -> StatKind.CharDevice
            OsConstants.S_ISBLK(st.st_mode) -> StatKind.BlockDevice
            OsConstants.S_ISSOCK(st.st_mode) -> StatKind.Socket
            else -> StatKind.Other
        }
        return FileStat(
            kind = kind,
            mode = st.st_mode and PERMISSION_MASK,
            uid = st.st_uid,
            gid = st.st_gid,
            size = st.st_size,
            modifiedSeconds = st.st_mtime,
            device = st.st_dev,
            inode = st.st_ino,
            links = st.st_nlink,
            deviceMajor = majorOf(st.st_rdev),
            deviceMinor = minorOf(st.st_rdev),
        )
    }
}

/** The JVM stat unit tests use on Linux and macOS, where the `unix:` view exists. */
internal object NioStatSource : StatSource {
    override fun lstat(path: Path): FileStat {
        val attributes = Files.readAttributes(path, "unix:*", LinkOption.NOFOLLOW_LINKS)
        val mode = attributes["mode"] as Int
        val kind = when (mode and TYPE_MASK) {
            S_IFREG -> StatKind.File
            S_IFDIR -> StatKind.Directory
            S_IFLNK -> StatKind.Symlink
            S_IFIFO -> StatKind.Fifo
            S_IFCHR -> StatKind.CharDevice
            S_IFBLK -> StatKind.BlockDevice
            S_IFSOCK -> StatKind.Socket
            else -> StatKind.Other
        }
        val rdev = (attributes["rdev"] as Number).toLong()
        return FileStat(
            kind = kind,
            mode = mode and PERMISSION_MASK,
            uid = attributes["uid"] as Int,
            gid = attributes["gid"] as Int,
            size = attributes["size"] as Long,
            modifiedSeconds = (attributes["lastModifiedTime"] as java.nio.file.attribute.FileTime).to(java.util.concurrent.TimeUnit.SECONDS),
            device = (attributes["dev"] as Number).toLong(),
            inode = (attributes["ino"] as Number).toLong(),
            links = (attributes["nlink"] as Number).toLong(),
            deviceMajor = majorOf(rdev),
            deviceMinor = minorOf(rdev),
        )
    }
}

private const val PERMISSION_MASK = 0xFFF
private const val TYPE_MASK = 0xF000
private const val S_IFSOCK = 0xC000
private const val S_IFLNK = 0xA000
private const val S_IFREG = 0x8000
private const val S_IFBLK = 0x6000
private const val S_IFDIR = 0x4000
private const val S_IFCHR = 0x2000
private const val S_IFIFO = 0x1000

/** The Linux `dev_t` split, which glibc's `major()` and `minor()` also use. */
internal fun majorOf(rdev: Long): Int = (((rdev shr 8) and 0xFFF) or ((rdev shr 32) and 0xFFFFF000L)).toInt()

internal fun minorOf(rdev: Long): Int = ((rdev and 0xFF) or ((rdev shr 12) and 0xFFFFFF00L)).toInt()
