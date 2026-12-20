package dev.zerotermux.fullbackup.data

import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** A symbolic link whose own modification time a restore puts back; [path] is relative to the restore root. */
internal class LinkTime(val path: String, val seconds: Long)

/**
 * Sets the modification time of symbolic links themselves. Java's file API only follows links
 * and Android's `Os` has no `lutimes`, so the platform `touch -h` does it, one process for the
 * whole batch: a Termux prefix holds thousands of links and a process each would take minutes.
 */
internal object LinkTimes {
    private const val BATCH = 2000
    private val FORMAT = java.time.format.DateTimeFormatter.ofPattern("yyyyMMddHHmm.ss").withZone(java.time.ZoneOffset.UTC)

    /**
     * `-t` in UTC, because it is the one time syntax Android's toybox, GNU and BSD `touch` all
     * read; `-d @seconds` is not understood on macOS, where the unit tests run.
     */
    fun script(links: List<LinkTime>): String = buildString {
        append("export TZ=UTC\n")
        for (link in links) {
            val stamp = FORMAT.format(java.time.Instant.ofEpochSecond(link.seconds))
            append("touch -h -t ").append(stamp).append(" -- ").append(quote(link.path)).append('\n')
        }
    }

    /** Runs [script] with `sh` from [root]; throws [IOException] when a link time could not be set. */
    fun run(root: Path, script: String, timeoutSeconds: Long = 600) {
        if (script.isEmpty()) return
        val process = ProcessBuilder("sh", "-s").directory(root.toFile()).redirectErrorStream(true).start()
        // Feed from a thread: a script larger than the pipe buffer would block here while sh blocks on its output.
        val writer = Thread {
            try {
                process.outputStream.use { it.write(script.toByteArray(Charsets.UTF_8)) }
            } catch (_: IOException) {
                // sh exited early; its status below says why.
            }
        }.apply { isDaemon = true; start() }
        val output = process.inputStream.readBytes().toString(Charsets.UTF_8)
        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            throw IOException("setting link times did not finish")
        }
        writer.join(2_000)
        if (process.exitValue() != 0) throw IOException("setting link times failed: ${output.take(300)}")
    }

    fun apply(root: Path, links: List<LinkTime>) {
        links.chunked(BATCH).forEach { run(root, script(it)) }
    }

    private fun quote(path: String) = "'" + path.replace("'", "'\\''") + "'"
}
