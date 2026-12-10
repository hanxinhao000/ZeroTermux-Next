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
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import dev.zerotermux.plugins.PluginRequest
import dev.zerotermux.plugins.PluginResponse
import dev.zerotermux.plugins.PluginScriptResult
import dev.zerotermux.plugins.ScriptFailure
import dev.zerotermux.plugins.ScriptFailureKind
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
                    runInterruptible {
                        spawned.process.waitFor(PluginScriptProtocol.KILL_GRACE_MS, TimeUnit.MILLISECONDS)
                    }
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
     * Spawns [spec] for a call that answers and then keeps running — the `runtime.start`
     * supervisor. The request goes to standard input as usual, but instead of waiting for
     * the process to exit this waits up to [responseTimeoutMs] for the first complete JSON
     * object on standard output. Once it arrives the process stays alive under the returned
     * [PersistentScriptCall]; the caller owns its lifetime through [PersistentScriptCall.close].
     * A process that exits or stays silent past the deadline is killed like a timed-out call.
     */
    suspend fun runPersistent(
        spec: LaunchSpec,
        request: PluginRequest,
        responseTimeoutMs: Long,
        maxOutput: Int = PluginScriptProtocol.DEFAULT_MAX_OUTPUT,
    ): PersistentScriptResult {
        require(responseTimeoutMs > 0) { "responseTimeoutMs must be positive" }
        require(maxOutput > 0) { "maxOutput must be positive" }
        return withContext(Dispatchers.IO) {
            val spawned = spawn(spec)
            writeRequestAsync(spawned.process, request)
            val stdout = ResponseReader(spawned.process.inputStream, maxOutput) {
                killTree(spawned, force = true)
            }
            val stderr = PipeReader(spawned.process.errorStream, keepTail = true)
            var ready = false
            // Every failure below reads pipe output the reader threads may still be
            // draining; they get the same bounded grace run() gives them so a fast
            // exit cannot lose its last lines.
            suspend fun drainStderr() {
                stderr.await(READER_GRACE_MS)
            }
            try {
                val deadline = System.nanoTime() +
                    TimeUnit.MILLISECONDS.toNanos(responseTimeoutMs)
                while (!stdout.responded && spawned.process.isAlive &&
                    System.nanoTime() < deadline
                ) {
                    delay(EXIT_POLL_MS)
                }
                when {
                    stdout.responded -> when (
                        val decoded = PluginScriptProtocol.decodeResponse(stdout.responseText())
                    ) {
                        is DecodedResponse.Response -> {
                            ready = true
                            PersistentScriptResult.Ready(decoded.response, PersistentScriptCall(spawned))
                        }
                        is DecodedResponse.Invalid -> {
                            killTree(spawned, force = true)
                            drainStderr()
                            PersistentScriptResult.Failed(
                                ScriptFailure(
                                    ScriptFailureKind.InvalidJson,
                                    stderrTail = stderr.text(),
                                    detail = decoded.detail,
                                ),
                            )
                        }
                        DecodedResponse.MissingOk -> {
                            killTree(spawned, force = true)
                            drainStderr()
                            PersistentScriptResult.Failed(
                                ScriptFailure(ScriptFailureKind.MissingOk, stderrTail = stderr.text()),
                            )
                        }
                    }
                    spawned.process.isAlive -> {
                        // The deadline passed with no response: same treatment as a timeout.
                        killTree(spawned, force = false)
                        runInterruptible {
                            spawned.process.waitFor(PluginScriptProtocol.KILL_GRACE_MS, TimeUnit.MILLISECONDS)
                        }
                        if (spawned.process.isAlive) killTree(spawned, force = true)
                        awaitExit(spawned.process, KILL_WAIT_MS)
                        drainStderr()
                        PersistentScriptResult.Failed(
                            ScriptFailure(ScriptFailureKind.Timeout, stderrTail = stderr.text()),
                        )
                    }
                    else -> {
                        // The process exited before answering; whatever it printed still decodes
                        // through the normal rules so an `ok: false` reply survives. Both pipes
                        // get the drain grace first: the response may have arrived just before
                        // the exit the poll noticed.
                        coroutineScope {
                            val outDone = async { stdout.await(READER_GRACE_MS) }
                            val errDone = async { stderr.await(READER_GRACE_MS) }
                            outDone.await()
                            errDone.await()
                        }
                        // This branch only runs once isAlive() reported dead, so
                        // exitValue() is safe; anything else would be a bug worth
                        // surfacing instead of papering over with a fake exit code.
                        PersistentScriptResult.Failed(
                            PluginScriptProtocol.exitedEarlyFailure(
                                exitCode = spawned.process.exitValue(),
                                stdoutOverflowed = stdout.overflowed(),
                                stdout = stdout.responseText(),
                                stderrTail = stderr.text(),
                            ),
                        )
                    }
                }
            } catch (e: CancellationException) {
                killTree(spawned, force = true)
                runCatching { spawned.process.waitFor(KILL_WAIT_MS, TimeUnit.MILLISECONDS) }
                throw e
            } finally {
                // A ready call keeps its pipes: the supervisor may keep writing, and closing
                // them here would SIGPIPE the process the caller just took ownership of.
                if (!ready) {
                    runCatching { spawned.process.inputStream.close() }
                    runCatching { spawned.process.errorStream.close() }
                }
            }
        }
    }

    /**
     * The JSON-Lines variant of [runPersistent] for calls whose process keeps running
     * after its response — `service.start` and protocol-v2 `run: "background"` scripts.
     * Standard output is read line by line: the first line that is a JSON object carrying
     * "ok" is the response (same [PersistentScriptResult] contract as [runPersistent]),
     * and every other complete JSON line is parsed into a [PluginScriptEvent] delivered
     * to [onEvent] on the reader thread, before and after the response alike. A process
     * that exits or stays silent past the deadline fails exactly like [runPersistent]'s.
     */
    suspend fun runPersistentEvents(
        spec: LaunchSpec,
        request: PluginRequest,
        responseTimeoutMs: Long,
        maxOutput: Int = PluginScriptProtocol.DEFAULT_MAX_OUTPUT,
        onEvent: (PluginScriptEvent) -> Unit = {},
    ): PersistentScriptResult {
        require(responseTimeoutMs > 0) { "responseTimeoutMs must be positive" }
        require(maxOutput > 0) { "maxOutput must be positive" }
        return withContext(Dispatchers.IO) {
            val spawned = spawn(spec)
            writeRequestAsync(spawned.process, request)
            val stdout = EventReader(spawned.process.inputStream, maxOutput, onEvent) {
                killTree(spawned, force = true)
            }
            val stderr = PipeReader(spawned.process.errorStream, keepTail = true)
            var ready = false
            suspend fun drainStderr() {
                stderr.await(READER_GRACE_MS)
            }
            try {
                val deadline = System.nanoTime() +
                    TimeUnit.MILLISECONDS.toNanos(responseTimeoutMs)
                while (!stdout.responded && spawned.process.isAlive &&
                    System.nanoTime() < deadline
                ) {
                    delay(EXIT_POLL_MS)
                }
                when {
                    stdout.responded -> when (
                        val decoded = PluginScriptProtocol.decodeResponse(stdout.responseText())
                    ) {
                        is DecodedResponse.Response -> {
                            ready = true
                            PersistentScriptResult.Ready(decoded.response, PersistentScriptCall(spawned))
                        }
                        is DecodedResponse.Invalid -> {
                            killTree(spawned, force = true)
                            drainStderr()
                            PersistentScriptResult.Failed(
                                ScriptFailure(
                                    ScriptFailureKind.InvalidJson,
                                    stderrTail = stderr.text(),
                                    detail = decoded.detail,
                                ),
                            )
                        }
                        DecodedResponse.MissingOk -> {
                            killTree(spawned, force = true)
                            drainStderr()
                            PersistentScriptResult.Failed(
                                ScriptFailure(ScriptFailureKind.MissingOk, stderrTail = stderr.text()),
                            )
                        }
                    }
                    spawned.process.isAlive -> {
                        killTree(spawned, force = false)
                        runInterruptible {
                            spawned.process.waitFor(PluginScriptProtocol.KILL_GRACE_MS, TimeUnit.MILLISECONDS)
                        }
                        if (spawned.process.isAlive) killTree(spawned, force = true)
                        awaitExit(spawned.process, KILL_WAIT_MS)
                        drainStderr()
                        PersistentScriptResult.Failed(
                            ScriptFailure(ScriptFailureKind.Timeout, stderrTail = stderr.text()),
                        )
                    }
                    else -> {
                        coroutineScope {
                            val outDone = async { stdout.await(READER_GRACE_MS) }
                            val errDone = async { stderr.await(READER_GRACE_MS) }
                            outDone.await()
                            errDone.await()
                        }
                        PersistentScriptResult.Failed(
                            PluginScriptProtocol.exitedEarlyFailure(
                                exitCode = spawned.process.exitValue(),
                                stdoutOverflowed = stdout.overflowed(),
                                stdout = stdout.responseText(),
                                stderrTail = stderr.text(),
                            ),
                        )
                    }
                }
            } catch (e: CancellationException) {
                killTree(spawned, force = true)
                runCatching { spawned.process.waitFor(KILL_WAIT_MS, TimeUnit.MILLISECONDS) }
                throw e
            } finally {
                if (!ready) {
                    runCatching { spawned.process.inputStream.close() }
                    runCatching { spawned.process.errorStream.close() }
                }
            }
        }
    }

    /**
     * Blocks on [Process.waitFor] inside [runInterruptible]: zero wakeups while the
     * process runs, and coroutine cancellation interrupts the wait instead of polling.
     */
    private suspend fun awaitExit(process: Process, timeoutMs: Long): Boolean =
        runInterruptible { process.waitFor(timeoutMs, TimeUnit.MILLISECONDS) }

    /**
     * A spawned engine plus its pid, learned from the wrapper's pid file. [treePids]
     * snapshots the whole descendant set the first time a kill needs it: once the
     * root exits its children reparent and can no longer be found through it.
     */
    class Spawned(val process: Process, val pid: Long?) {
        val treePids: Set<Long> by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
            pid?.let { descendantsOf(it) + it }.orEmpty()
        }
    }

    /**
     * A script call that already answered and keeps running — the `runtime.start`
     * supervisor. [close] ends the whole process tree the way a timed-out call does;
     * it is idempotent and safe to call after the process already exited.
     */
    class PersistentScriptCall internal constructor(
        private val spawned: Spawned,
    ) {
        val alive: Boolean get() = spawned.process.isAlive

        /**
         * Suspends until the process exits and returns its exit code; cancellation
         * interrupts the blocking wait.
         */
        suspend fun awaitExit(): Int = runInterruptible { spawned.process.waitFor() }

        suspend fun close() {
            killTree(spawned, force = false)
            val exited = runInterruptible {
                spawned.process.waitFor(PluginScriptProtocol.KILL_GRACE_MS, TimeUnit.MILLISECONDS)
            }
            if (!exited) killTree(spawned, force = true)
            awaitExit(spawned.process, KILL_WAIT_MS)
            runCatching { spawned.process.inputStream.close() }
            runCatching { spawned.process.errorStream.close() }
        }
    }

    /** The outcome of [PluginScriptRunner.runPersistent]. */
    sealed interface PersistentScriptResult {
        /** The script answered; [call] stays alive until the caller closes it. */
        data class Ready(val response: PluginResponse, val call: PersistentScriptCall) :
            PersistentScriptResult

        data class Failed(val failure: ScriptFailure) : PersistentScriptResult
    }

    /**
     * Starts [spec] through a `sh` wrapper that writes its own pid to [pidFile]
     * and then `exec`s the engine, so the engine inherits the pid and the pipes.
     * The file is only a rendezvous for the pid; it is removed as soon as the
     * pid is read.
     */
    internal suspend fun spawn(
        spec: LaunchSpec,
        pidFile: File = File.createTempFile("zt-plugin-pid-", ".txt"),
    ): Spawned {
        try {
            val command = listOf("sh", "-c", SPAWN_SCRIPT, "sh", pidFile.absolutePath) +
                listOf(spec.executable) + spec.arguments
            val process = ProcessBuilder(command)
                .apply {
                    environment().putAll(spec.environment)
                    directory(File(spec.workingDirectory))
                }
                .start()
            return try {
                Spawned(process, readPid(pidFile))
            } catch (e: CancellationException) {
                // The pid read suspends; a cancel landing there must kill the engine
                // like a cancelled call does instead of leaving it running ownerless.
                killTree(Spawned(process, pidInFile(pidFile)), force = true)
                runCatching { process.waitFor(KILL_WAIT_MS, TimeUnit.MILLISECONDS) }
                throw e
            }
        } finally {
            pidFile.delete()
        }
    }

    /** The pid the wrapper dropped into [file], or null while it has not landed. */
    private fun pidInFile(file: File): Long? = runCatching {
        file.takeIf { it.isFile && it.length() > 0 }
            ?.readText()
            ?.trim()
            ?.toLongOrNull()
            ?.takeIf { it > 0 }
    }.getOrNull()

    /** Waits briefly for the wrapper to drop its pid into [file]; null when it never does. */
    private suspend fun readPid(file: File): Long? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PIDFILE_WAIT_MS)
        while (System.nanoTime() < deadline) {
            pidInFile(file)?.let { return it }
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

    /**
     * Reads standard output until the first complete JSON object arrives, then keeps
     * draining the pipe so a chatty supervisor cannot block on a full buffer. Bytes past
     * the object are discarded; bytes before it stay in [buffer] for diagnostics.
     */
    private class ResponseReader(
        private val input: InputStream,
        private val limit: Int,
        private val onOverflow: (() -> Unit)? = null,
    ) {
        private val buffer = StringBuilder()
        private var span: IntRange? = null
        private var overflowed = false
        private val done = CountDownLatch(1)

        val responded: Boolean get() = synchronized(buffer) { span != null }

        init {
            thread(isDaemon = true, name = "plugin-script-response") {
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
                            if (span == null && !overflowed) {
                                buffer.append(String(chunk, 0, read, StandardCharsets.UTF_8))
                                if (buffer.length > limit) {
                                    overflowed = true
                                    overflowNow = true
                                } else {
                                    span = PluginScriptProtocol.jsonObjectSpan(buffer.toString())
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

        /** The response object's text once [responded]; everything read so far otherwise. */
        fun responseText(): String = synchronized(buffer) {
            span?.let { buffer.substring(it.first, it.last + 1) } ?: buffer.toString()
        }

        /** Waits up to [timeoutMs] for the pipe to close; false means a writer still holds it. */
        fun await(timeoutMs: Long): Boolean = done.await(timeoutMs, TimeUnit.MILLISECONDS)

        fun overflowed(): Boolean = synchronized(buffer) { overflowed }
    }

    /**
     * Reads standard output as JSON Lines for a call whose process outlives its response.
     * The first complete line that is a JSON object carrying "ok" becomes the response —
     * kept verbatim for [PluginScriptProtocol.decodeResponse] — and every other complete
     * JSON line is parsed into a [PluginScriptEvent] handed to [onEvent] on the reader
     * thread. A line still open at end of file counts as complete; lines that are not
     * JSON objects are ignored. Everything read is kept up to [limit] for diagnostics;
     * past it [onOverflow] fires once and the process is killed by the caller.
     */
    private class EventReader(
        private val input: InputStream,
        private val limit: Int,
        private val onEvent: (PluginScriptEvent) -> Unit,
        private val onOverflow: (() -> Unit)? = null,
    ) {
        private val lock = Any()
        private val raw = StringBuilder()
        private var pending = StringBuilder()
        private var response: String? = null
        private var overflowed = false
        private val done = CountDownLatch(1)

        val responded: Boolean get() = synchronized(lock) { response != null }

        init {
            thread(isDaemon = true, name = "plugin-script-events") {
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
                        val events = mutableListOf<PluginScriptEvent>()
                        synchronized(lock) {
                            if (!overflowed) {
                                val text = String(chunk, 0, read, StandardCharsets.UTF_8)
                                // raw is diagnostics for the not-yet-answered phase only;
                                // once the response line is stored it would just grow for
                                // the life of a chatty service. pending feeds the line
                                // splitter and stays bounded by the longest single line.
                                if (!responded) raw.append(text)
                                pending.append(text)
                                if ((!responded && raw.length > limit) || pending.length > limit) {
                                    overflowed = true
                                    overflowNow = true
                                } else {
                                    drainLines(events)
                                }
                            }
                        }
                        if (overflowNow) onOverflow?.invoke()
                        events.forEach(onEvent)
                    }
                    // End of file ends the last line even without its newline.
                    val tail = mutableListOf<PluginScriptEvent>()
                    synchronized(lock) {
                        if (!overflowed && pending.isNotEmpty()) {
                            handleLine(pending.toString(), tail)
                            pending = StringBuilder()
                        }
                    }
                    tail.forEach(onEvent)
                } finally {
                    done.countDown()
                }
            }
        }

        /** Splits [pending] at newlines; each complete line goes through [handleLine]. */
        private fun drainLines(events: MutableList<PluginScriptEvent>) {
            while (true) {
                val newline = pending.indexOf('\n')
                if (newline < 0) return
                val line = pending.substring(0, newline)
                pending.delete(0, newline + 1)
                handleLine(line, events)
            }
        }

        /** One complete line: the ok-carrying one is the response, the rest become events. */
        private fun handleLine(line: String, events: MutableList<PluginScriptEvent>) {
            val trimmed = line.removeSuffix("\r").trim()
            if (trimmed.isEmpty()) return
            if (response == null && isResponseLine(trimmed)) {
                response = trimmed
                return
            }
            parseScriptEvent(trimmed)?.let(events::add)
        }

        /** Waits up to [timeoutMs] for the pipe to close; false means a writer still holds it. */
        fun await(timeoutMs: Long): Boolean = done.await(timeoutMs, TimeUnit.MILLISECONDS)

        /** The response line once [responded]; everything read so far otherwise. */
        fun responseText(): String = synchronized(lock) { response ?: raw.toString() }

        fun overflowed(): Boolean = synchronized(lock) { overflowed }
    }
}
