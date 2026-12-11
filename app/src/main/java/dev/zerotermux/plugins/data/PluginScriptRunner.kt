package dev.zerotermux.plugins.data

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import dev.zerotermux.plugins.BackgroundScriptResult
import dev.zerotermux.plugins.PluginResponse
import dev.zerotermux.plugins.PluginScriptEvent
import dev.zerotermux.plugins.PluginScriptResult
import dev.zerotermux.plugins.ScriptFailure
import dev.zerotermux.plugins.ScriptFailureKind
import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.runtime.data.ChrootLaunch
import dev.zerotermux.runtime.feedStdinScript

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
    private const val DRAIN_POLL_MS = 10L
    private const val KILL_WAIT_MS = 5_000L
    private const val PIDFILE_WAIT_MS = 3_000L
    private const val PID_POLL_MS = 10L
    private const val READY_WAIT_MS = 5_000L
    private const val READY_POLL_MS = 10L
    private const val SIGNAL_TERM = 15
    private const val SIGNAL_KILL = 9

    /** `sh -c` body: report our pid, shift it out of the arguments, exec the engine. */
    private const val SPAWN_SCRIPT = "echo \$\$ >\"\$1\"; shift; exec \"\$@\""

    /**
     * Background runs outlive the call that started them, so their waiters live on a
     * process-wide scope; the app's death ends them and the registry marks them interrupted.
     */
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Runs the encoded request [requestJson] under [spec]. [timeoutMs] must be positive;
     * [maxOutput] is the standard-output cap in bytes. Standard output is JSON Lines: event
     * lines reach [onEvent] as they arrive and the `ok` line becomes the response. A failure
     * to spawn the process throws [IOException] instead of producing a
     * [PluginScriptResult]. Cancelling the call kills the process tree before the
     * cancellation proceeds.
     */
    suspend fun run(
        spec: LaunchSpec,
        requestJson: String,
        timeoutMs: Long,
        maxOutput: Int = PluginScriptProtocol.DEFAULT_MAX_OUTPUT,
        onEvent: (PluginScriptEvent) -> Unit = {},
    ): PluginScriptResult {
        require(timeoutMs > 0) { "timeoutMs must be positive" }
        require(maxOutput > 0) { "maxOutput must be positive" }
        return withContext(Dispatchers.IO) {
            val spawned = spawn(spec)
            writeRequestAsync(spawned.process, requestJson)
            val decoder = PluginScriptProtocol.StreamDecoder()
            val stdout = LineReader(spawned.process.inputStream, maxOutput, onOverflow = {
                killTree(spawned, force = true)
            }) { line ->
                decoder.feed(line, onEvent)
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
                // A script can leave grandchildren holding the pipes open, so EOF
                // may never arrive; finish() drains whatever is buffered instead.
                finishReaders(stdout, stderr)
                PluginScriptProtocol.interpret(
                    exitCode = if (spawned.process.isAlive) -1 else spawned.process.exitValue(),
                    timedOut = timedOut,
                    stdoutOverflowed = stdout.overflowed(),
                    decoder = decoder,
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
     * the process to exit this waits up to [responseTimeoutMs] for the first line carrying
     * `ok` on standard output. Once it arrives the process stays alive under the returned
     * [PersistentScriptCall]; the caller owns its lifetime through
     * [PersistentScriptCall.close]. Event lines — before and after the response — reach
     * [PersistentScriptCall.events]. A process that exits or stays silent past the
     * deadline is killed like a timed-out call.
     */
    suspend fun runPersistent(
        spec: LaunchSpec,
        requestJson: String,
        responseTimeoutMs: Long,
        maxOutput: Int = PluginScriptProtocol.DEFAULT_MAX_OUTPUT,
        onEvent: (PluginScriptEvent) -> Unit = {},
    ): PersistentScriptResult {
        require(responseTimeoutMs > 0) { "responseTimeoutMs must be positive" }
        require(maxOutput > 0) { "maxOutput must be positive" }
        return withContext(Dispatchers.IO) {
            val spawned = spawn(spec)
            writeRequestAsync(spawned.process, requestJson)
            val decoder = PluginScriptProtocol.StreamDecoder(eventsAfterResponse = true)
            val events = MutableSharedFlow<PluginScriptEvent>(extraBufferCapacity = 64)
            val stdout = LineReader(spawned.process.inputStream, maxOutput, onOverflow = {
                killTree(spawned, force = true)
            }) { line ->
                decoder.feed(line) { event ->
                    events.tryEmit(event)
                    onEvent(event)
                }
            }
            val stderr = PipeReader(spawned.process.errorStream, keepTail = true)
            var ready = false
            // Every failure below reads pipe output the reader threads may still be
            // draining; they get the same bounded grace run() gives them so a fast
            // exit cannot lose its last lines.
            suspend fun drainStderr() {
                stderr.finish()
            }
            try {
                val deadline = System.nanoTime() +
                    TimeUnit.MILLISECONDS.toNanos(responseTimeoutMs)
                while (!decoder.responded && spawned.process.isAlive &&
                    System.nanoTime() < deadline
                ) {
                    delay(EXIT_POLL_MS)
                }
                when {
                    decoder.responded && decoder.invalid == null -> {
                        ready = true
                        PersistentScriptResult.Ready(
                            decoder.response!!,
                            PersistentScriptCall(spawned, events),
                        )
                    }
                    decoder.invalid != null -> {
                        killTree(spawned, force = true)
                        drainStderr()
                        PersistentScriptResult.Failed(
                            ScriptFailure(
                                ScriptFailureKind.InvalidJson,
                                stderrTail = stderr.text(),
                                detail = decoder.invalid,
                            ),
                        )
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
                        // through the normal rules so an `ok: false` reply survives. finish()
                        // drains both pipes: the response may have arrived just before the exit
                        // the poll noticed, newline or not.
                        finishReaders(stdout, stderr)
                        // This branch only runs once isAlive() reported dead, so
                        // exitValue() is safe; anything else would be a bug worth
                        // surfacing instead of papering over with a fake exit code.
                        PersistentScriptResult.Failed(
                            PluginScriptProtocol.exitedEarlyFailure(
                                exitCode = spawned.process.exitValue(),
                                stdoutOverflowed = stdout.overflowed(),
                                decoder = decoder,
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
                if (!ready) closePipes(spawned.process)
            }
        }
    }

    /**
     * Spawns [spec] for a run with no time limit — a user-triggered background operation.
     * The request goes to standard input as usual and standard output decodes as JSON
     * Lines exactly like [run]; the difference is that nothing here ever times out.
     * The returned [BackgroundScriptCall] carries the outcome once the process ends and
     * its [BackgroundScriptCall.cancel] sends SIGTERM, then SIGKILL after the cancel
     * grace period.
     */
    suspend fun startBackground(
        spec: LaunchSpec,
        requestJson: String,
        maxOutput: Int = PluginScriptProtocol.DEFAULT_MAX_OUTPUT,
        onEvent: (PluginScriptEvent) -> Unit = {},
    ): BackgroundScriptCall {
        require(maxOutput > 0) { "maxOutput must be positive" }
        return withContext(Dispatchers.IO) {
            val spawned = spawn(spec)
            writeRequestAsync(spawned.process, requestJson)
            val decoder = PluginScriptProtocol.StreamDecoder()
            val stdout = LineReader(spawned.process.inputStream, maxOutput, onOverflow = {
                killTree(spawned, force = true)
            }) { line ->
                decoder.feed(line, onEvent)
            }
            val stderr = PipeReader(spawned.process.errorStream, keepTail = true)
            BackgroundScriptCall(spawned, decoder, stdout, stderr)
        }
    }

    /**
     * Blocks on [Process.waitFor] inside [runInterruptible]: zero wakeups while the
     * process runs, and coroutine cancellation interrupts the wait instead of polling.
     */
    private suspend fun awaitExit(process: Process, timeoutMs: Long): Boolean =
        runInterruptible { process.waitFor(timeoutMs, TimeUnit.MILLISECONDS) }

    /** Waits for the process to exit with no deadline; cancellation still interrupts it. */
    private suspend fun awaitExit(process: Process) {
        runInterruptible { process.waitFor() }
    }

    /** Drains both readers, side by side so one stuck pipe cannot double the delay. */
    private suspend fun finishReaders(stdout: LineReader, stderr: PipeReader) =
        coroutineScope {
            val outDone = async { stdout.finish() }
            val errDone = async { stderr.finish() }
            outDone.await()
            errDone.await()
        }

    /** Closes the process's pipes; the readers' blocked reads then end and their last lines still arrive. */
    private fun closePipes(process: Process) {
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
    }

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
        /** Event lines the supervisor prints after (and before) its response. */
        val events: SharedFlow<PluginScriptEvent>,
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

    /**
     * A background run in flight: [await] suspends until the process ends and yields its
     * [BackgroundScriptResult]; [cancel] asks the whole process tree to stop — SIGTERM
     * first, SIGKILL after [PluginScriptProtocol.CANCEL_GRACE_MS] — and the run then
     * reports [BackgroundScriptResult.Cancelled]. Both are idempotent.
     */
    class BackgroundScriptCall internal constructor(
        private val spawned: Spawned,
        private val decoder: PluginScriptProtocol.StreamDecoder,
        private val stdout: LineReader,
        private val stderr: PipeReader,
    ) {
        private val cancelRequested = AtomicBoolean(false)
        private val done: Deferred<BackgroundScriptResult> = backgroundScope.async { finish() }

        suspend fun await(): BackgroundScriptResult = done.await()

        fun cancel() {
            if (done.isCompleted || !cancelRequested.compareAndSet(false, true)) return
            killTree(spawned, force = false)
            backgroundScope.launch {
                delay(PluginScriptProtocol.CANCEL_GRACE_MS)
                if (spawned.process.isAlive) killTree(spawned, force = true)
            }
        }

        private suspend fun finish(): BackgroundScriptResult {
            awaitExit(spawned.process)
            // Same drain as run(): grandchildren may hold the pipes open, so EOF
            // may never arrive; finish() takes whatever is buffered.
            finishReaders(stdout, stderr)
            if (cancelRequested.get()) return BackgroundScriptResult.Cancelled
            return when (
                val result = PluginScriptProtocol.interpret(
                    exitCode = if (spawned.process.isAlive) -1 else spawned.process.exitValue(),
                    timedOut = false,
                    stdoutOverflowed = stdout.overflowed(),
                    decoder = decoder,
                    stderrTail = stderr.text(),
                )
            ) {
                is PluginScriptResult.Responded ->
                    BackgroundScriptResult.Responded(result.response)
                is PluginScriptResult.Failed -> BackgroundScriptResult.Failed(result.failure)
            }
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
        // su specs hand their work to the root shell on stdin; the plugin request
        // JSON follows on the same pipe, but the shell may read past its `exec`
        // line and drop whatever arrived with it. A marker line dropped just
        // before the exec proves the script was consumed, so the request only
        // goes out after the marker file appears.
        val readyFile = if (spec.stdinScript != null) absentTempFile() else null
        try {
            val stdinSpec = if (readyFile != null) {
                spec.copy(
                    stdinScript = markBeforeExec(
                        spec.stdinScript!!,
                        "echo ready >${ChrootLaunch.shellQuote(readyFile.absolutePath)}",
                    ),
                )
            } else {
                spec
            }
            val command = listOf("sh", "-c", SPAWN_SCRIPT, "sh", pidFile.absolutePath) +
                listOf(spec.executable) + spec.arguments
            val process = ProcessBuilder(command)
                .apply {
                    environment().putAll(spec.environment)
                    directory(File(spec.workingDirectory))
                }
                .start()
            process.feedStdinScript(stdinSpec, closeAfter = false)
            return try {
                if (readyFile != null) awaitFile(readyFile)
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
            readyFile?.delete()
        }
    }

    /** A temp path that does not exist yet, so a marker file's appearance means something. */
    private fun absentTempFile(): File? =
        File.createTempFile("zt-plugin-ready-", ".flag")
            .let { it.delete(); it.takeIf { f -> !f.exists() } }

    /**
     * Puts [marker] on its own line right before the script's last line, which is
     * the `exec` every su spec ends with. Only that one line is left unread when
     * the marker fires, so nothing the caller sends afterwards can be swallowed.
     */
    private fun markBeforeExec(script: String, marker: String): String {
        val body = script.removeSuffix("\n")
        val cut = body.lastIndexOf('\n').let { if (it < 0) 0 else it + 1 }
        return body.substring(0, cut) + marker + "\n" + body.substring(cut) + "\n"
    }

    /** Polls briefly for [file] to appear; gives up rather than failing the spawn. */
    private suspend fun awaitFile(file: File) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(READY_WAIT_MS)
        while (System.nanoTime() < deadline) {
            if (file.exists()) return
            delay(READY_POLL_MS)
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
    private fun writeRequest(stream: OutputStream, requestJson: String) {
        try {
            stream.use {
                it.write(requestJson.toByteArray(StandardCharsets.UTF_8))
            }
        } catch (e: IOException) {
            // The script may exit before reading its request; its exit status and
            // standard error describe the failure better than a broken pipe does.
        }
    }

    /** The request write runs beside the readers; nobody waits on it past the call's end. */
    private fun writeRequestAsync(process: Process, requestJson: String) {
        thread(isDaemon = true, name = "plugin-script-stdin") {
            writeRequest(process.outputStream, requestJson)
        }
    }

    /**
     * Reads one pipe on a daemon thread so the caller can stop waiting instead of
     * hanging on a writer that outlives the process. [limit] caps the bytes kept
     * for standard output (past it [onOverflow] fires once); [keepTail] keeps only
     * the last [PluginScriptProtocol.STDERR_TAIL_BYTES] for standard error.
     *
     * The drain polls [InputStream.available] instead of blocking in read(): a
     * descendant can keep the pipe open after the process exits, so EOF may never
     * arrive and closing our end does not reliably wake a reader already blocked
     * on it. Polling takes whatever is buffered; [finish] stops the thread after
     * one last sweep, so the final bytes are never stranded behind a held-open
     * pipe.
     */
    class PipeReader(
        private val input: InputStream,
        private val limit: Int = Int.MAX_VALUE,
        private val keepTail: Boolean = false,
        private val onOverflow: (() -> Unit)? = null,
    ) {
        private val buffer = ByteArrayOutputStream()
        private var overflowed = false
        private val done = CountDownLatch(1)
        @Volatile private var finishing = false

        init {
            thread(isDaemon = true, name = "plugin-script-pipe") {
                val chunk = ByteArray(READ_BUFFER)
                try {
                    while (true) {
                        var idle = true
                        while (true) {
                            val avail = input.available()
                            if (avail <= 0) break
                            val read = input.read(chunk, 0, minOf(chunk.size, avail))
                            if (read <= 0) break
                            idle = false
                            store(chunk, read)
                        }
                        if (finishing) break
                        if (idle) Thread.sleep(DRAIN_POLL_MS)
                    }
                } catch (e: IOException) {
                    // the stream was closed after the process died
                } finally {
                    done.countDown()
                }
            }
        }

        private fun store(chunk: ByteArray, read: Int) {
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

        /** Stops draining and waits, bounded, for the last buffered bytes. */
        fun finish() {
            finishing = true
            done.await(READER_GRACE_MS, TimeUnit.MILLISECONDS)
            runCatching { input.close() }
        }

        fun text(): String = synchronized(buffer) { String(buffer.toByteArray(), StandardCharsets.UTF_8) }

        fun overflowed(): Boolean = synchronized(buffer) { overflowed }
    }

    /**
     * Reads standard output as JSON Lines: bytes accumulate until a `\n` and each complete
     * line goes to [onLine]; a trailing line without a newline is delivered when the drain
     * ends — at pipe close, or when [finish] stops it after the process exited. The byte
     * count is capped at [limit] — past it [onOverflow] fires once and further lines are
     * dropped while the pipe keeps draining so a runaway script cannot block on a full
     * buffer. `\n` never occurs inside a multi-byte UTF-8 sequence, so splitting on it
     * cannot cut a character in half.
     *
     * Like [PipeReader] the drain polls [InputStream.available] instead of blocking in
     * read(): a descendant can keep the pipe open after the process exits, so EOF may
     * never arrive. [finish] stops the thread after one last sweep and the pending
     * tail is still delivered, newline or not.
     */
    class LineReader(
        private val input: InputStream,
        private val limit: Int,
        private val onOverflow: (() -> Unit)? = null,
        private val onLine: (String) -> Unit,
    ) {
        private val pending = ByteArrayOutputStream()
        private var total = 0
        private var overflowed = false
        private val done = CountDownLatch(1)
        @Volatile private var finishing = false

        init {
            thread(isDaemon = true, name = "plugin-script-lines") {
                val chunk = ByteArray(READ_BUFFER)
                try {
                    while (true) {
                        var idle = true
                        while (true) {
                            val avail = input.available()
                            if (avail <= 0) break
                            val read = input.read(chunk, 0, minOf(chunk.size, avail))
                            if (read <= 0) break
                            idle = false
                            processChunk(chunk, read)
                        }
                        if (finishing) break
                        if (idle) Thread.sleep(DRAIN_POLL_MS)
                    }
                } catch (e: IOException) {
                    // the stream was closed after the process died
                } finally {
                    // The last line may end at EOF without a newline — or at finish().
                    synchronized(pending) {
                        if (pending.size() > 0 && !overflowed) {
                            onLine(String(pending.toByteArray(), StandardCharsets.UTF_8))
                        }
                    }
                    done.countDown()
                }
            }
        }

        private fun processChunk(chunk: ByteArray, read: Int) {
            var start = 0
            for (i in 0 until read) {
                if (chunk[i] != '\n'.code.toByte()) continue
                emit(chunk, start, i)
                start = i + 1
            }
            if (start < read) append(chunk, start, read)
        }

        private fun append(chunk: ByteArray, from: Int, to: Int) {
            var overflowNow = false
            synchronized(pending) {
                if (overflowed) return
                total += to - from
                if (total > limit) {
                    overflowed = true
                    overflowNow = true
                    pending.reset()
                } else {
                    pending.write(chunk, from, to - from)
                }
            }
            if (overflowNow) onOverflow?.invoke()
        }

        private fun emit(chunk: ByteArray, from: Int, to: Int) {
            var overflowNow = false
            synchronized(pending) {
                if (overflowed) return
                total += to - from + 1 // the newline itself counts toward the cap
                if (total > limit) {
                    overflowed = true
                    overflowNow = true
                    pending.reset()
                } else {
                    pending.write(chunk, from, to - from)
                    onLine(String(pending.toByteArray(), StandardCharsets.UTF_8))
                    pending.reset()
                }
            }
            if (overflowNow) onOverflow?.invoke()
        }

        /** Stops draining and waits, bounded, for the last buffered bytes. */
        fun finish() {
            finishing = true
            done.await(READER_GRACE_MS, TimeUnit.MILLISECONDS)
            runCatching { input.close() }
        }

        fun overflowed(): Boolean = synchronized(pending) { overflowed }
    }

}
