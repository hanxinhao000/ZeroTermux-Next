package dev.zerotermux.app

import android.content.Context
import dev.zerotermux.files.data.ProcessSuCommandRunner
import dev.zerotermux.fullbackup.data.LinkTime
import dev.zerotermux.fullbackup.data.LinkTimes
import dev.zerotermux.fullbackup.data.SuArchive
import dev.zerotermux.fullbackup.data.SuArchiveSink
import dev.zerotermux.fullbackup.data.SuArchiveSinkFactory
import dev.zerotermux.fullbackup.data.SuArchiveSource
import dev.zerotermux.fullbackup.data.SwapRoot
import dev.zerotermux.fullbackup.data.keepsRecordedOwner
import dev.zerotermux.runtime.RuntimePaths
import dev.zerotermux.runtime.data.ChrootLaunch
import dev.zerotermux.runtime.data.findSuPath
import dev.zerotermux.runtime.data.runtimePaths
import dev.zerotermux.runtime.feedStdinScript
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** A root `tar` failed; [mountsRemain] is set when it refused because something is mounted under the data. */
internal class FullBackupSuException(
    message: String,
    val mountsRemain: Boolean,
    /** su itself refused the command: root is not granted to the app. */
    val denied: Boolean = false,
) : IOException(message)

/**
 * The root `tar` the full data package uses for the subtrees the app cannot read or write as
 * itself (files root created inside the data directory, the root-owned rootfs of a chroot
 * environment). tar keeps owner, mode, hard links, devices and named pipes; sockets are left
 * out the way the environment export leaves them, because tar cannot store them.
 */
internal class FullBackupSu(private val context: Context) : SuArchiveSource, SuArchiveSinkFactory {
    private fun paths(): RuntimePaths = runtimePaths(context).copy(suPath = findSuPath())

    fun available(): Boolean = findSuPath() != null

    override fun estimateBytes(base: Path, roots: List<String>): Long? {
        val paths = paths()
        if (paths.suPath == null) return null
        val spec = FullBackupSuScripts.size(paths, base, roots) ?: return null
        val process = ProcessSuCommandRunner.startProcess(spec) ?: return null
        process.feedStdinScript(spec)
        val out = process.inputStream.readBytes().toString(Charsets.UTF_8)
        process.waitFor(30, TimeUnit.SECONDS)
        return out.lineSequence().firstOrNull { it.startsWith("SIZE ") }?.removePrefix("SIZE ")?.trim()?.toLongOrNull()
    }

    override fun open(base: Path, roots: List<String>): SuArchive {
        val paths = paths()
        if (paths.suPath == null) throw FullBackupSuException("su is not available", mountsRemain = false)
        val list = writeList(base, roots)
        val exclude = File(list.parentFile, "su-sockets.xcl")
        val script = FullBackupSuScripts.pack(paths, base, roots, list.path, exclude.path)
        val spec = ChrootLaunch.suScriptSpec(paths, script)
        val process = ProcessSuCommandRunner.startProcess(spec)
            ?: throw FullBackupSuException("su could not start", mountsRemain = false)
        process.feedStdinScript(spec)
        val errors = ErrorCollector(process.errorStream)
        return object : SuArchive {
            override val input: InputStream = process.inputStream

            override fun finish() {
                val finished = process.waitFor(30, TimeUnit.SECONDS)
                if (!finished) {
                    process.destroyForcibly()
                    throw FullBackupSuException("su did not finish", mountsRemain = false)
                }
                errors.join()
                if (process.exitValue() != 0) throw errors.failure(process.exitValue())
            }

            override fun close() {
                if (process.isAlive) process.destroyForcibly()
                list.delete()
                exclude.delete()
            }
        }
    }

    override fun openSink(base: Path, roots: List<String>): SuArchiveSink {
        val paths = paths()
        if (paths.suPath == null) throw FullBackupSuException("su is not available", mountsRemain = false)
        val script = FullBackupSuScripts.unpack(paths, base, roots, READY)
        val spec = ChrootLaunch.suScriptSpec(paths, script)
        val process = ProcessSuCommandRunner.startProcess(spec)
            ?: throw FullBackupSuException("su could not start", mountsRemain = false)
        process.feedStdinScript(spec, closeAfter = false)
        val errors = ErrorCollector(process.errorStream)
        val ready = readLine(process.inputStream)
        if (ready != READY) {
            process.destroyForcibly()
            errors.join()
            throw errors.failure(process.waitFor())
        }
        return object : SuArchiveSink {
            override val output: OutputStream = process.outputStream

            override fun finish() {
                try {
                    process.outputStream.close()
                } catch (_: IOException) {
                    // tar already exited; its status below says why.
                }
                if (!process.waitFor(5, TimeUnit.MINUTES)) {
                    process.destroyForcibly()
                    throw FullBackupSuException("su did not finish", mountsRemain = false)
                }
                errors.join()
                if (process.exitValue() != 0) throw errors.failure(process.exitValue())
            }

            override fun abort() {
                process.destroyForcibly()
            }
        }
    }

    override fun setLinkTimes(base: Path, links: List<LinkTime>) {
        val paths = paths()
        if (paths.suPath == null) throw FullBackupSuException("su is not available", mountsRemain = false)
        // One list file for all links: a Termux prefix holds thousands, and the list sits where su can read it.
        val list = File(File(base.toFile(), SwapRoot.CONTROL_NAME).apply { mkdirs() }, "su-links.bin")
        list.writeBytes(LinkTimes.records(links))
        try {
            val spec = FullBackupSuScripts.linkTimes(paths, base, list.path)
                ?: throw FullBackupSuException("su is not available", mountsRemain = false)
            val result = kotlinx.coroutines.runBlocking { ProcessSuCommandRunner.run(spec, LINK_TIMEOUT_MS) }
            if (result.exitCode != 0) throw FullBackupSuException("link times failed: ${result.stderr.take(300)}", mountsRemain = false)
        } finally {
            list.delete()
        }
    }

    /** The roots, one per line, in a file under the data directory's own scratch folder where su can read it. */
    private fun writeList(base: Path, roots: List<String>): File {
        roots.forEach { require('\n' !in it) { "a root-owned path holds a line break" } }
        val dir = File(base.toFile(), SwapRoot.CONTROL_NAME).apply { mkdirs() }
        return File(dir, "su-roots.txt").apply { writeText(roots.joinToString("\n") + "\n", Charsets.UTF_8) }
    }

    private fun readLine(stream: InputStream): String? {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = stream.read()
            if (b < 0) return if (out.size() == 0) null else out.toString(Charsets.UTF_8.name())
            if (b == '\n'.code) return out.toString(Charsets.UTF_8.name()).trimEnd('\r')
            out.write(b)
        }
    }

    private companion object {
        const val READY = "READY"
        const val LINK_TIMEOUT_MS = 10 * 60 * 1000L
    }

    /** Reads tar's error output on its own thread, so a full pipe never stalls the data stream. */
    private class ErrorCollector(stream: InputStream) {
        private val buffer = ByteArrayOutputStream()
        private val thread = Thread {
            val chunk = ByteArray(2048)
            try {
                while (true) {
                    val n = stream.read(chunk)
                    if (n < 0) break
                    if (buffer.size() < MAX_BYTES) buffer.write(chunk, 0, minOf(n, MAX_BYTES - buffer.size()))
                }
            } catch (_: IOException) {
                // The process ended; what was read is all there is.
            }
        }.also { it.isDaemon = true; it.start() }

        fun join() = thread.join(2_000)

        fun failure(code: Int): FullBackupSuException =
            FullBackupSuScripts.failure(code, synchronized(buffer) { buffer.toString(Charsets.UTF_8.name()) })

        private companion object {
            const val MAX_BYTES = 64 * 1024
        }
    }
}
