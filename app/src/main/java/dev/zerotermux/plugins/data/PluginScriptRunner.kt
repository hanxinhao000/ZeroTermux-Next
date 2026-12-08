package dev.zerotermux.plugins.data

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import dev.zerotermux.plugins.PluginRequest
import dev.zerotermux.plugins.PluginScriptResult
import dev.zerotermux.runtime.LaunchSpec

/**
 * Runs one plugin script call: spawns the engine [LaunchSpec], writes the
 * encoded request to the script's standard input and closes it, then collects
 * standard output (capped, killing the process tree past the cap) and the tail
 * of standard error in parallel. On timeout the whole process tree is
 * signalled, then killed after a grace period.
 *
 * The spawned process leads its own little world: a `sh` wrapper reports its
 * pid through a file and `exec`s the engine, so the engine keeps the wrapper's
 * pid and standard streams. Killing walks the parent-child table read from
 * /proc (or `ps` where /proc does not exist) and signals every descendant —
 * the JDK's process-inspection API is absent from the Android SDK, so it
 * cannot be used here even though the JVM provides it. Tracking parents
 * rather than process groups also survives engines that re-session children.
 *
 * The process handling is plain JVM plus POSIX tools so unit tests can point
 * a [LaunchSpec] straight at `/bin/sh -c ...`.
 */
internal object PluginScriptRunner {

    private const val READ_BUFFER = 8 * 1024
    private const val EXIT_POLL_MS = 50L
    private const val READER_GRACE_MS = 2_000L
    private const val KILL_WAIT_MS = 5_000L
    private const val PIDFILE_WAIT_MS = 3_000L
    private const val PID_POLL_MS = 10L
    private const val SIGNAL_TERM = 15
    private const val SIGNAL_KILL = 9

    /** `sh -c` body: report our pid, shift it out of the arguments, exec the engine. */
    private const val SPAWN_SCRIPT = "echo \$\$ >\"\$1\"; shift; exec \"\$@\""

    /**
     * Runs [request] under [spec]. [timeoutMs] must be positive; [maxOutput] is
     * the standard-output cap in bytes. A failure to spawn the process throws
     * [IOException] instead of producing a [PluginScriptResult]. Cancelling the
     * call kills the process tree before the cancellation proceeds.
     */
    suspend fun run(
        spec: LaunchSpec,
        request: PluginRequest,
        timeoutMs: Long,
        maxOutput: Int = PluginScriptProtocol.DEFAULT_MAX_OUTPUT,
    ): PluginScriptResult {
        require(timeoutMs > 0) { "timeoutMs must be positive" }
        require(maxOutput > 0) { "maxOutput must be positive" }
        return withContext(Dispatchers.IO) {
            val spawned = spawn(spec)
            writeRequestAsync(spawned.process, request)
            val stdout = PipeReader(spawned.process.inputStream, limit = maxOutput) {
                killTree(spawned, force = true)
            }
            val stderr = PipeReader(spawned.process.errorStream, keepTail = true)
            try {
                val timedOut = !awaitExit(spawned.process, timeoutMs)
                if (timedOut) {
                    killTree(spawned, force = false)
                    val deadline = System.nanoTime() +
                        TimeUnit.MILLISECONDS.toNanos(PluginScriptProtocol.KILL_GRACE_MS)
                    while (spawned.process.isAlive && System.nanoTime() < deadline) delay(10)
                    if (spawned.process.isAlive) killTree(spawned, force = true)
                    awaitExit(spawned.process, KILL_WAIT_MS)
                }
                // A script can leave grandchildren holding the pipes open, so the
                // readers get a bounded grace period and whatever arrived so far
                // is used; waiting on them unbounded could hang the call forever.
                // The waits run side by side so one stuck pipe cannot double the delay.
                coroutineScope {
                    val outDone = async { stdout.await(READER_GRACE_MS) }
                    val errDone = async { stderr.await(READER_GRACE_MS) }
                    outDone.await()
                    errDone.await()
                }
                runCatching { spawned.process.inputStream.close() }
                runCatching { spawned.process.errorStream.close() }
                PluginScriptProtocol.interpret(
                    exitCode = if (spawned.process.isAlive) -1 else spawned.process.exitValue(),
                    timedOut = timedOut,
                    stdoutOverflowed = stdout.overflowed(),
                    stdout = stdout.text(),
                    stderrTail = stderr.text(),
                )
            } catch (e: CancellationException) {
                killTree(spawned, force = true)
                runCatching { spawned.process.waitFor(KILL_WAIT_MS, TimeUnit.MILLISECONDS) }
                throw e
            }
        }
    }

    /**
     * Polls [Process.isAlive] instead of [Process.waitFor]: the poll delay is
     * cancellable, so a cancelled call unwinds here and kills the process
     * instead of blocking in native code.
     */
    private suspend fun awaitExit(process: Process, timeoutMs: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (process.isAlive) {
            if (System.nanoTime() >= deadline) return false
            delay(EXIT_POLL_MS)
        }
        return true
    }

    /**
     * A spawned engine plus its pid, learned from the wrapper's pid file. [treePids]
     * snapshots the whole descendant set the first time a kill needs it: once the
     * root exits its children reparent and can no longer be found through it.
     */
    private class Spawned(val process: Process, val pid: Long?) {
        val treePids: Set<Long> by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
            pid?.let { descendantsOf(it) + it }.orEmpty()
        }
    }

    /**
     * Starts [spec] through a `sh` wrapper that writes its own pid to a temp file
     * and then `exec`s the engine, so the engine inherits the pid and the pipes.
     * The file is only a rendezvous for the pid; it is removed as soon as the
     * pid is read.
     */
    private suspend fun spawn(spec: LaunchSpec): Spawned {
        val pidFile = File.createTempFile("zt-plugin-pid-", ".txt")
        try {
            val command = listOf("sh", "-c", SPAWN_SCRIPT, "sh", pidFile.absolutePath) +
                listOf(spec.executable) + spec.arguments
            val process = ProcessBuilder(command)
                .apply {
                    environment().putAll(spec.environment)
                    directory(File(spec.workingDirectory))
                }
                .start()
            return Spawned(process, readPid(pidFile))
        } finally {
            pidFile.delete()
        }
    }

    /** Waits briefly for the wrapper to drop its pid into [file]; null when it never does. */
    private suspend fun readPid(file: File): Long? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PIDFILE_WAIT_MS)
        while (System.nanoTime() < deadline) {
            val pid = runCatching {
                file.takeIf { it.isFile && it.length() > 0 }
                    ?.readText()
                    ?.trim()
                    ?.toLongOrNull()
            }.getOrNull()
            if (pid != null && pid > 0) return pid
            delay(PID_POLL_MS)
        }
        return null
    }

    /**
     * Signals the engine and every descendant. [force] picks SIGKILL over
     * SIGTERM; the descendant list comes from [Spawned.treePids], snapshotted
     * while the root was still alive so reparented children are still covered.
     */
    private fun killTree(spawned: Spawned, force: Boolean) {
        val pids = spawned.treePids
        if (pids.isEmpty()) {
            // The pid never arrived: all that is left is the direct child handle.
            runCatching { if (force) spawned.process.destroyForcibly() else spawned.process.destroy() }
            return
        }
        signal(pids, if (force) SIGNAL_KILL else SIGNAL_TERM)
    }

    /** Delivers [signal] to every pid in one `kill` invocation; missing pids are ignored. */
    private fun signal(pids: Collection<Long>, signal: Int) {
        runCatching {
            ProcessBuilder(listOf("kill", "-$signal") + pids.map { it.toString() })
                .redirectErrorStream(true)
                .start()
                .waitFor()
        }
    }

    /** Pids whose parent is [root], found by walking the process table breadth-first. */
    private fun descendantsOf(root: Long): Set<Long> {
        val table = processTable() ?: return emptySet()
        val children = HashMap<Long, MutableList<Long>>()
        table.forEach { (pid, ppid) -> children.getOrPut(ppid) { mutableListOf() }.add(pid) }
        val found = LinkedHashSet<Long>()
        val queue = ArrayDeque(children[root].orEmpty())
        while (queue.isNotEmpty()) {
            val pid = queue.removeFirst()
            if (found.add(pid)) queue.addAll(children[pid].orEmpty())
        }
        return found
    }

    /**
     * pid -> ppid for every visible process: read straight out of /proc where it
     * exists (Android and Linux), falling back to `ps` elsewhere (macOS).
     */
    private fun processTable(): Map<Long, Long>? {
        val proc = File("/proc")
        if (proc.isDirectory) return readProcTable(proc) ?: readPsTable()
        return readPsTable()
    }

    private fun readProcTable(proc: File): Map<Long, Long>? {
        val table = HashMap<Long, Long>()
        for (entry in proc.listFiles().orEmpty()) {
            val pid = entry.name.toLongOrNull() ?: continue
            // stat looks like "1234 (cmd name) S 1 1234 ..."; the comm field may
            // itself contain spaces and parentheses, so parse after the last ')'.
            val stat = runCatching { entry.resolve("stat").readText() }.getOrNull() ?: continue
            val close = stat.lastIndexOf(')')
            if (close < 0) continue
            // fields[0] is the state; fields[1] is the ppid.
            val fields = stat.substring(close + 1).trim().split(Regex("\\s+"))
            val ppid = fields.getOrNull(1)?.toLongOrNull() ?: continue
            table[pid] = ppid
        }
        return table
    }

    private fun readPsTable(): Map<Long, Long>? {
        val output = runCatching {
            // The header line and blank lines fail the numeric parse and are skipped.
            ProcessBuilder("ps", "-A", "-o", "pid,ppid")
                .redirectErrorStream(true)
                .start()
                .inputStream.bufferedReader()
                .readText()
        }.getOrNull() ?: return null
        val table = HashMap<Long, Long>()
        for (line in output.lineSequence()) {
            val fields = line.trim().split(Regex("\\s+"))
            if (fields.size < 2) continue
            val pid = fields[0].toLongOrNull() ?: continue
            val ppid = fields[1].toLongOrNull() ?: continue
            table[pid] = ppid
        }
        return table
    }

    /** Writes the request and closes standard input so the script sees end of file. */
    private fun writeRequest(stream: OutputStream, request: PluginRequest) {
        try {
            stream.use {
                it.write(PluginScriptProtocol.encodeRequest(request).toByteArray(StandardCharsets.UTF_8))
            }
        } catch (e: IOException) {
            // The script may exit before reading its request; its exit status and
            // standard error describe the failure better than a broken pipe does.
        }
    }

    /** The request write runs beside the readers; nobody waits on it past the call's end. */
    private fun writeRequestAsync(process: Process, request: PluginRequest) {
        thread(isDaemon = true, name = "plugin-script-stdin") {
            writeRequest(process.outputStream, request)
        }
    }

    /**
     * Reads one pipe on a daemon thread so the caller can stop waiting instead of
     * hanging on a writer that outlives the process. [limit] caps the bytes kept
     * for standard output (past it [onOverflow] fires once); [keepTail] keeps only
     * the last [PluginScriptProtocol.STDERR_TAIL_BYTES] for standard error.
     */
    private class PipeReader(
        private val input: InputStream,
        private val limit: Int = Int.MAX_VALUE,
        private val keepTail: Boolean = false,
        private val onOverflow: (() -> Unit)? = null,
    ) {
        private val buffer = ByteArrayOutputStream()
        private var overflowed = false
        private val done = CountDownLatch(1)

        init {
            thread(isDaemon = true, name = "plugin-script-pipe") {
                val chunk = ByteArray(READ_BUFFER)
                try {
                    while (true) {
                        val read = try {
                            input.read(chunk)
                        } catch (e: IOException) {
                            -1 // the stream was closed after the process died
                        }
                        if (read < 0) break
                        var overflowNow = false
                        synchronized(buffer) {
                            if (!overflowed) {
                                buffer.write(chunk, 0, read)
                                if (keepTail && buffer.size() > PluginScriptProtocol.STDERR_TAIL_BYTES) {
                                    val all = buffer.toByteArray()
                                    buffer.reset()
                                    buffer.write(
                                        all,
                                        all.size - PluginScriptProtocol.STDERR_TAIL_BYTES,
                                        PluginScriptProtocol.STDERR_TAIL_BYTES,
                                    )
                                } else if (!keepTail && buffer.size() > limit) {
                                    overflowed = true
                                    overflowNow = true
                                }
                            }
                        }
                        if (overflowNow) onOverflow?.invoke()
                    }
                } finally {
                    done.countDown()
                }
            }
        }

        /** Waits up to [timeoutMs] for the pipe to close; false means a writer still holds it. */
        fun await(timeoutMs: Long): Boolean = done.await(timeoutMs, TimeUnit.MILLISECONDS)

        fun text(): String = synchronized(buffer) { String(buffer.toByteArray(), StandardCharsets.UTF_8) }

        fun overflowed(): Boolean = synchronized(buffer) { overflowed }
    }
}
