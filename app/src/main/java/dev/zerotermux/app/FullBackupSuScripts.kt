package dev.zerotermux.app

import dev.zerotermux.fullbackup.data.keepsRecordedOwner
import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.runtime.RuntimePaths
import dev.zerotermux.runtime.ZtRootError
import dev.zerotermux.runtime.data.ChrootLaunch
import dev.zerotermux.runtime.data.ZtRoot
import java.nio.file.Path

/**
 * The root scripts of the full data package. Everything that touches the files goes through
 * `libztroot.so`, so the result does not depend on the toybox the device ships (`du`, `find`,
 * `awk`, `chown`, `chcon` and `touch` differ between Android versions); only `tar` is left to
 * the device, in the option subset every toybox accepts: `-X`, `-T`, `-cf -` and `-xpf -`.
 */
internal object FullBackupSuScripts {

    /** su printing the bytes a tar stream of [roots] takes, as `SIZE <bytes>`. */
    fun size(paths: RuntimePaths, base: Path, roots: List<String>): LaunchSpec? =
        ZtRoot.spec(paths, ZtRoot.Command("size", listOf(base.toString()) + roots), mountMaster = false)

    /**
     * tar writing [roots] to standard output, with the unix sockets left out (tar cannot store
     * them): `list-sockets` writes the exclusion patterns to [exclude], behind the mount guard
     * of every root, so a mounted tree is refused in the same process that would read it.
     * [list] holds the roots one per line.
     */
    fun pack(paths: RuntimePaths, base: Path, roots: List<String>, list: String, exclude: String): String {
        val guards = roots.map { "$base/$it" }
        val sockets = ZtRoot.commandLine(
            paths,
            ZtRoot.Command("list-sockets", listOf(exclude, base.toString()) + roots, guards),
        )
        return "cd ${ChrootLaunch.shellQuote(base.toString())} || exit 1\n" +
            // Standard output is the archive, so the socket log goes to the error stream.
            "$sockets >&2 || exit \$?\n" +
            "exec tar -X ${ChrootLaunch.shellQuote(exclude)} -cf - -T ${ChrootLaunch.shellQuote(list)}\n"
    }

    /**
     * tar extracting standard input into [base]. [ready] is printed first, from inside the
     * braces so the shell has parsed the whole block and its input buffer is empty when the
     * tar bytes arrive for tar to read.
     *
     * tar as root gives new files the su domain's level without the app's categories, and
     * restorecon does not reset a level on a file whose type already matches. The staging
     * directory, created by the app, carries the right context, so it is copied onto each
     * extracted subtree. Only a chroot environment's rootfs keeps the owners the package
     * recorded; anything else root wrote into the app's data (a marker file, a log) belongs to
     * the app again, as on a fresh install where no root session ever ran.
     */
    fun unpack(paths: RuntimePaths, base: Path, roots: List<String>, ready: String): String = buildString {
        append("{\n")
        append("cd ${ChrootLaunch.shellQuote(base.toString())} || exit 1\n")
        append("printf '$ready\\n'\n")
        append("tar -xpf -\n")
        append("rc=\$?\n")
        append("[ \$rc = 0 ] || exit \$rc\n")
        for (root in roots) {
            val option = if (keepsRecordedOwner(root)) "--context-like" else "--like"
            val command = ZtRoot.commandLine(
                paths,
                ZtRoot.Command("chown-tree", listOf("$base/$root", option, base.toString())),
            )
            append("$command || exit \$?\n")
        }
        append("exit 0\n")
        append("}\n")
    }

    /** su setting the times of the symbolic links listed in [list] (see `ztroot utimes`). */
    fun linkTimes(paths: RuntimePaths, base: Path, list: String): LaunchSpec? =
        ZtRoot.spec(paths, ZtRoot.Command("utimes", listOf(base.toString(), list)), mountMaster = false)

    /** The exit status Magisk and KernelSU give a command the manager refused. */
    private const val SU_DENIED_EXIT = 13

    /** The failure of a root script that exited with [code] after writing [errorText]. */
    fun failure(code: Int, errorText: String): FullBackupSuException {
        val denied = code == SU_DENIED_EXIT && "denied" in errorText.lowercase()
        // The socket log and the progress lines come before the real error and would push it out of the message.
        val reason = errorText.lineSequence()
            .filterNot { it.startsWith("SOCKET ") || it.startsWith("PROGRESS ") }
            .joinToString("\n")
        return FullBackupSuException(
            "su tar failed ($code): ${reason.take(400)}",
            mountsRemain = ZtRootError.parse(errorText)?.mountsRemain == true,
            denied = denied,
        )
    }
}
