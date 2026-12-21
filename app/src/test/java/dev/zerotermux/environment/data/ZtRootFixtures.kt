package dev.zerotermux.environment.data

import dev.zerotermux.runtime.ZtRootError
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/** Helpers the `ztroot` subcommand tests share. */
internal object ZtRootFixtures {

    val isRoot: Boolean get() = System.getProperty("user.name") == "root"

    /** The mount-point check reads the Linux mount table; the program compiles it out elsewhere. */
    val isLinux: Boolean get() = System.getProperty("os.name") == "Linux"

    fun uid(path: Path, follow: Boolean = false): Int = attribute(path, "unix:uid", follow)

    fun gid(path: Path, follow: Boolean = false): Int = attribute(path, "unix:gid", follow)

    /** The full st_mode, file type bits included. */
    fun mode(path: Path, follow: Boolean = false): Int = attribute(path, "unix:mode", follow)

    fun permissions(path: Path): Int = mode(path) and 0b111_111_111_111

    fun nlink(path: Path): Int = attribute(path, "unix:nlink", false)

    private fun attribute(path: Path, name: String, follow: Boolean): Int {
        val options = if (follow) emptyArray() else arrayOf(LinkOption.NOFOLLOW_LINKS)
        return (Files.getAttribute(path, name, *options) as Number).toInt()
    }

    fun symlink(link: File, target: String) {
        link.parentFile?.mkdirs()
        Files.createSymbolicLink(link.toPath(), File(target).toPath())
    }

    /**
     * A unix socket named [name] in [directory]. The path stays relative to the process's own
     * working directory because a socket path is limited to about a hundred bytes, which a
     * temporary folder on macOS exceeds.
     */
    fun socket(directory: File, name: String) {
        val process = ProcessBuilder("python3", "-c", "import socket,sys; socket.socket(socket.AF_UNIX).bind(sys.argv[1])", name)
            .directory(directory).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "could not create a socket: $output" }
    }

    /** A mount table file listing [mountPoints], for the program's `ZTROOT_MOUNTS_FILE`. */
    fun mountTable(dir: File, vararg mountPoints: String): Map<String, String> {
        val file = File.createTempFile("mounts", ".txt", dir)
        file.writeText(mountPoints.joinToString("") { "dev $it ext4 rw 0 0\n" })
        return mapOf("ZTROOT_MOUNTS_FILE" to file.path)
    }

    fun error(stderr: String): ZtRootError = checkNotNull(ZtRootError.parse(stderr)) { "no error line in: $stderr" }

    /** The NUL-terminated fields of a `ztroot` list file. */
    fun nulList(vararg fields: String): ByteArray =
        fields.joinToString("") { it + "\u0000" }.toByteArray(Charsets.UTF_8)
}
