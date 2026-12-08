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
 * destroyed, then forced after a grace period.
 *
 * The process handling is plain JVM so unit tests can point a [LaunchSpec]
 * straight at `/bin/sh -c ...`.
 */
internal object PluginScriptRunner {

    private const val READ_BUFFER = 8 * 1024
    private const val EXIT_POLL_MS = 50L
    private const val READER_GRACE_MS = 2_000L
    private const val KILL_WAIT_MS = 5_000L

    /**
     * Runs [request] under [spec]. [timeoutMs] must be positive; [maxOutput] is
     * the standard-output cap in bytes. A failure to spawn the process (missing
     * engine binary, bad working directory) throws [IOException] instead of
     * producing a [PluginScriptResult]. Cancelling the call kills the process
     * tree before the cancellation proceeds.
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
            // java.lang.Process.toHandle() only exists from API 36, so the process's
            // handle is found through ProcessHandle.current().children() instead:
            // snapshot the children before spawning, then the newcomer is ours.
            val before = childPids()
            val process = ProcessBuilder(listOf(spec.executable) + spec.arguments)
                .apply {
                    environment().putAll(spec.environment)
                    directory(File(spec.workingDirectory))
                }
                .start()
            val spawned = Spawned(process, spawnedHandle(before, spec))
            writeRequestAsync(process, request)
            val stdout = PipeReader(process.inputStream, limit = maxOutput) {
                killTree(spawned, force = true)
            }
            val stderr = PipeReader(process.errorStream, keepTail = true)
            try {
                val timedOut = !awaitExit(process, timeoutMs)
                if (timedOut) {
                    killTree(spawned, force = false)
                    val deadline = System.nanoTime() +
                        TimeUnit.MILLISECONDS.toNanos(PluginScriptProtocol.KILL_GRACE_MS)
                    while (process.isAlive && System.nanoTime() < deadline) delay(10)
                    if (process.isAlive) killTree(spawned, force = true)
                    awaitExit(process, KILL_WAIT_MS)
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
                runCatching { process.inputStream.close() }
                runCatching { process.errorStream.close() }
                PluginScriptProtocol.interpret(
                    exitCode = if (process.isAlive) -1 else process.exitValue(),
                    timedOut = timedOut,
                    stdoutOverflowed = stdout.overflowed(),
                    stdout = stdout.text(),
                    stderrTail = stderr.text(),
                )
            } catch (e: CancellationException) {
                killTree(spawned, force = true)
                runCatching { process.waitFor(KILL_WAIT_MS, TimeUnit.MILLISECONDS) }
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

    /** A spawned process plus the [ProcessHandle] found for it, when one could be identified. */
    private class Spawned(val process: Process, val handle: ProcessHandle?)

    /** Pids of this process's current children; empty when the platform cannot list them. */
    private fun childPids(): Set<Long> = runCatching {
        ProcessHandle.current().children().iterator().asSequence()
            .map { it.pid() }
            .toSet()
    }.getOrDefault(emptySet())

    /**
     * The handle of the process [ProcessBuilder.start] just produced: a child of this
     * process that was not in [before]. With several newcomers only a command line
     * matching [spec] is accepted; anything ambiguous yields null and the caller falls
     * back to killing the root process alone.
     */
    private fun spawnedHandle(before: Set<Long>, spec: LaunchSpec): ProcessHandle? {
        val candidates = runCatching {
            ProcessHandle.current().children().iterator().asSequence()
                .filter { it.pid() !in before }
                .filter { runCatching { it.isAlive }.getOrDefault(false) }
                .toList()
        }.getOrNull().orEmpty()
        return when {
            candidates.isEmpty() -> null
            candidates.size == 1 -> candidates.single().takeIf { matchesSpec(it, spec) }
            else -> candidates.filter { matchesSpec(it, spec) }.singleOrNull()
        }
    }

    /**
     * True when the handle's command line is consistent with [spec]; inconclusive
     * (command and arguments both unavailable) counts as a match, a positive mismatch
     * does not — killing the wrong tree is worse than killing none.
     */
    private fun matchesSpec(handle: ProcessHandle, spec: LaunchSpec): Boolean {
        val info = runCatching { handle.info() }.getOrNull() ?: return true
        val command = info.command().orElse(null)
        val arguments = info.arguments().orElse(null)?.toSet()
        if (command == null && arguments == null) return true
        val exeName = File(spec.executable).name
        val commandOk = command == null || command == spec.executable ||
            command.endsWith("/$spec.executable") || File(command).name == exeName
        val argsOk = arguments == null || arguments.containsAll(spec.arguments)
        return commandOk && argsOk
    }

    /**
     * Signals the process and every descendant. The descendant handles are
     * resolved while the root still lives: once it exits its children reparent
     * and leave the tree, so the list must be taken first.
     */
    private fun killTree(spawned: Spawned, force: Boolean) {
        val process = spawned.process
        if (!process.isAlive) return
        val descendants = spawned.handle?.let { handle ->
            runCatching { handle.descendants().iterator().asSequence().toList() }.getOrNull()
        }.orEmpty()
        descendants.forEach { child ->
            runCatching { if (force) child.destroyForcibly() else child.destroy() }
        }
        runCatching { if (force) process.destroyForcibly() else process.destroy() }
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
