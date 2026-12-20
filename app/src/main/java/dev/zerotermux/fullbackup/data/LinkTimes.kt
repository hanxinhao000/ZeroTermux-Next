package dev.zerotermux.fullbackup.data

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** A symbolic link whose own modification time a restore puts back; [path] is relative to the restore root. */
internal class LinkTime(val path: String, val seconds: Long)

/** Restores what the app's own file API cannot: set-id and sticky bits, and the times of symbolic links. */
internal interface TreeAttributes : LinkTimeSetter {
    /** Sets the whole mode (0..07777) of [path], set-id and sticky bits included; throws [IOException] on failure. */
    fun setMode(path: Path, mode: Int)
}

/**
 * Sets the modification time of symbolic links themselves. Java's file API only follows links,
 * Android's `Os` has no `lutimes` and the device's `touch -h` varies between versions, so
 * `libztroot.so utimes` does it, one process for the whole list: a Termux prefix holds
 * thousands of links and a process each would take minutes.
 */
internal interface LinkTimeSetter {
    /** Sets the time of every link in [links] below [root]; throws [IOException] when one could not be set. */
    fun set(root: Path, links: List<LinkTime>)
}

internal object LinkTimes {
    /** The records `ztroot utimes` reads: seconds and path, each ended by a NUL. */
    fun records(links: List<LinkTime>): ByteArray {
        val out = ByteArrayOutputStream()
        for (link in links) {
            out.write(link.seconds.toString().toByteArray(Charsets.UTF_8))
            out.write(0)
            out.write(link.path.toByteArray(Charsets.UTF_8))
            out.write(0)
        }
        return out.toByteArray()
    }
}

/** [LinkTimeSetter] running the app's own copy of `libztroot.so` at [program], as the app's user. */
internal class ZtRootLinkTimes(private val program: String, private val timeoutSeconds: Long = 600) : LinkTimeSetter {
    override fun set(root: Path, links: List<LinkTime>) {
        if (links.isEmpty()) return
        val process = ProcessBuilder(program, "utimes", root.toString(), "/dev/stdin")
            .redirectErrorStream(true).start()
        // Feed from a thread: a list larger than the pipe buffer would block here while the program blocks on its output.
        val writer = Thread {
            try {
                process.outputStream.use { it.write(LinkTimes.records(links)) }
            } catch (_: IOException) {
                // The program exited early; its status below says why.
            }
        }.apply { isDaemon = true; start() }
        val output = process.inputStream.readBytes().toString(Charsets.UTF_8)
        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            throw IOException("setting link times did not finish")
        }
        writer.join(2_000)
        if (process.exitValue() != 0) {
            // The program's fixed failure line says what and where; progress lines before it do not.
            val reason = output.lineSequence().lastOrNull { it.startsWith("ztroot-error ") } ?: output.take(300)
            throw IOException("setting link times failed: ${reason.take(300)}")
        }
    }
}

/**
 * [TreeAttributes] on a device: `chmod(2)` through [android.system.Os], which keeps the sticky bit
 * of a directory like /tmp and the setgid bit of one the app's group owns, and the app's own copy of
 * `libztroot.so` at [program] for the link times.
 */
internal class OsTreeAttributes(program: String) : TreeAttributes {
    private val linkTimes = ZtRootLinkTimes(program)

    override fun setMode(path: Path, mode: Int) {
        try {
            android.system.Os.chmod(path.toString(), mode and MODE_MASK)
        } catch (e: android.system.ErrnoException) {
            throw IOException("cannot set the mode of $path: ${e.message}", e)
        }
    }

    override fun set(root: Path, links: List<LinkTime>) = linkTimes.set(root, links)

    private companion object {
        const val MODE_MASK = 0xFFF
    }
}
