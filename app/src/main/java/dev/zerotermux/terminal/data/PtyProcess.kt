package dev.zerotermux.terminal.data

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.terminal.TerminalTransport
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The reader and the waitpid reaper park for the session's whole life; giving them a
 * dedicated pool keeps Dispatchers.IO free for real IO however many sessions run.
 */
internal val ptyDispatcher: CoroutineDispatcher = Executors
    .newCachedThreadPool { runnable -> Thread(runnable, "zt-pty").apply { isDaemon = true } }
    .asCoroutineDispatcher()

/** Largest winsize dimension; ws_row/ws_col are unsigned shorts. */
internal const val MAX_WINDOW_SIZE = 65535

/** UTF-8 bytes for one execve argument; a NUL would silently truncate the C string. */
internal fun execField(text: String): ByteArray {
    require(0.toChar() !in text) { "exec argument contains NUL" }
    return text.toByteArray(Charsets.UTF_8)
}

/** argv for execve: the executable path as argv[0], then LaunchSpec.arguments. */
internal fun ptyArgv(spec: LaunchSpec): Array<ByteArray> =
    (listOf(spec.executable) + spec.arguments).map(::execField).toTypedArray()

/** envp for execve: LaunchSpec.environment as "NAME=value"; the child inherits nothing else. */
internal fun ptyEnv(spec: LaunchSpec): Array<ByteArray> =
    spec.environment.map { (name, value) ->
        require(name.isNotEmpty() && '=' !in name) { "invalid environment name: '$name'" }
        execField("$name=$value")
    }.toTypedArray()

/**
 * Decodes a waitpid(2) status into the transport's exit status: the exit code
 * when the process exited, 128 + signal when a signal killed it (the shell's
 * `$?` convention), or null while the process has not terminated.
 */
internal fun waitStatusExitCode(status: Int): Int? = when {
    status < 0 -> null
    status and 0x7F == 0 -> (status ushr 8) and 0xFF
    status and 0x7F != 0x7F -> 128 + (status and 0x7F)
    else -> null
}

/**
 * The reader's park/drain cycle with the OS edges injected, so tests can count how
 * often an idle session wakes: [awaitReadable] must block until the master may have
 * output or the wake fires (poll(2) in production), and [drain] performs one
 * nonblocking pass, returning false once the fd is gone or the pty has hung up.
 */
internal suspend fun pumpPtyOutput(
    isClosed: () -> Boolean,
    awaitReadable: suspend () -> Unit,
    drain: suspend () -> Boolean,
) {
    while (!isClosed()) {
        awaitReadable()
        if (isClosed() || !drain()) break
    }
}

/**
 * A [TerminalTransport] backed by a local pseudo-terminal. [PtyProcess.start]
 * execve()s the [LaunchSpec] in a child that leads its own session, so job
 * control, Ctrl+C and SIGWINCH behave like a real terminal; PRoot and the
 * other engines sit behind the same LaunchSpec and need no special casing.
 *
 * Output is read on a dedicated pty-pool thread that parks in poll(2) — an idle
 * session wakes zero times — and forwarded in chunks; the flow completes when the
 * pty hangs up. [exitStatus] reports the exit code, or 128 + signal when the
 * process was killed by one.
 */
internal class PtyProcess private constructor(
    fd: Int,
    /** The child's pid; the environment backend reads it for /proc run stats. */
    val pid: Int,
    private val startupScript: File?,
) : TerminalTransport {

    private val masterFd: Int = fd
    // Kept referenced for the object's lifetime: ParcelFileDescriptor's cleaner
    // would otherwise close the fd out from under the reader and writer.
    private val masterPfd: ParcelFileDescriptor = ParcelFileDescriptor.adoptFd(fd)
    private val masterFileDescriptor: FileDescriptor = masterPfd.fileDescriptor
    private val poller = PtyPoller(masterFileDescriptor)
    private val scope = CoroutineScope(SupervisorJob() + ptyDispatcher)
    private val outputChannel = Channel<ByteArray>(OUTPUT_CHANNEL_CAPACITY)
    private val exitStatusFlow = MutableStateFlow<Int?>(null)
    /** Serializes whole write() calls so one call's bytes cannot interleave with another's. */
    private val writeMutex = Mutex()
    /** Serializes every raw-fd use that can race the reader thread's final close. */
    private val inputLock = Any()
    /** Whether the pty master is still open; guarded by [inputLock]. */
    private var fdOpen = true
    /** Set by close(): the reader winds down and writes are dropped. */
    @Volatile private var closing = false
    private val closed = AtomicBoolean(false)

    override val output: Flow<ByteArray> = flow {
        while (true) {
            val chunk = outputChannel.receiveCatching().getOrNull() ?: break
            emit(chunk)
        }
    }

    override val exitStatus: StateFlow<Int?> = exitStatusFlow

    init {
        scope.launch { readOutput() }
        scope.launch { waitForExit() }
    }

    /**
     * Spawns [spec] on a fresh pseudo-terminal with the given initial window
     * size. Throws [IOException] when the pty or the exec fails.
     */
    companion object {
        private const val TAG = "PtyProcess"
        private const val OUTPUT_READ_SIZE = 16 * 1024
        private const val OUTPUT_CHANNEL_CAPACITY = 64
        private const val WRITE_RETRY_DELAY_MS = 10L
        private const val FORCE_KILL_DELAY_MS = 2_000L
        private const val READ_CLOSED = -1
        private const val READ_AGAIN = -2
        private const val READ_INTERRUPTED = -3
        private const val WRITE_CLOSED = -1
        private const val WRITE_RETRY = -2
        private const val WRITE_FULL = -3

        init {
            System.loadLibrary("ztpty")
        }

        fun start(spec: LaunchSpec, columns: Int, rows: Int): PtyProcess {
            require(columns in 1..MAX_WINDOW_SIZE && rows in 1..MAX_WINDOW_SIZE) {
                "window size out of range: ${columns}x$rows"
            }
            // su implementations may rebuild the PTY and flush input during startup.
            // Run the script as the requested root shell so the PTY carries only guest input.
            val startupScript = spec.stdinScript?.let { body ->
                File.createTempFile(".zt-su-", ".sh", File(spec.workingDirectory)).also { script ->
                    try {
                        script.writeText("#!/system/bin/sh\n/system/bin/rm -f -- \"$0\"\n$body")
                        if (!script.setExecutable(true, true)) throw IOException("Cannot mark su script executable")
                    } catch (e: Exception) {
                        script.delete()
                        throw e
                    }
                }
            }
            try {
                val launch = startupScript?.let {
                    spec.copy(arguments = spec.arguments + listOf("--shell", it.absolutePath), stdinScript = null)
                } ?: spec
                val pidOut = IntArray(1)
                val fd = nativeSpawn(
                    executable = execField(launch.executable),
                    arguments = ptyArgv(launch),
                    environment = ptyEnv(launch),
                    workingDirectory = execField(launch.workingDirectory),
                    rows = rows,
                    columns = columns,
                    pidOut = pidOut,
                )
                if (fd < 0) throw IOException(Os.strerror(-fd))
                return try {
                    PtyProcess(fd, pidOut[0], startupScript)
                } catch (t: Throwable) {
                    // The child is running but its master fd could not be wrapped.
                    nativeKill(pidOut[0], OsConstants.SIGKILL)
                    nativeWaitPid(pidOut[0])
                    nativeClose(fd)
                    throw t
                }
            } catch (t: Throwable) {
                startupScript?.delete()
                throw t
            }
        }

        @JvmStatic
        private external fun nativeSpawn(
            executable: ByteArray,
            arguments: Array<ByteArray>,
            environment: Array<ByteArray>,
            workingDirectory: ByteArray,
            rows: Int,
            columns: Int,
            pidOut: IntArray,
        ): Int

        @JvmStatic
        private external fun nativeWaitPid(pid: Int): Int

        @JvmStatic
        private external fun nativeKill(pid: Int, signal: Int): Int

        @JvmStatic
        private external fun nativeSetWindowSize(fd: Int, rows: Int, columns: Int): Int

        @JvmStatic
        private external fun nativeClose(fd: Int): Int
    }

    /**
     * Drains the master fd until hangup or [close]; always releases the fd. The master is
     * O_NONBLOCK (writes rely on EAGAIN), so the reader parks in poll(2) — zero wakeups
     * while the session is idle — and [close] rings the wake pipe to end the wait at once.
     */
    private suspend fun readOutput() {
        val buffer = ByteArray(OUTPUT_READ_SIZE)
        try {
            pumpPtyOutput(
                isClosed = { closing },
                awaitReadable = { poller.await() },
                drain = { drainMaster(buffer) },
            )
        } catch (e: ClosedSendChannelException) {
            // close() ended the channel while a send was parked.
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "pty read failed", e)
        } finally {
            synchronized(inputLock) {
                if (fdOpen) {
                    // Closing through the PFD keeps its cleaner from closing
                    // the fd a second time after we are gone.
                    runCatching { masterPfd.close() }
                    fdOpen = false
                }
            }
            runCatching { poller.close() }
            outputChannel.close()
        }
    }

    /**
     * One nonblocking pass over the master: emits every chunk readable right now.
     * True when the fd hit EAGAIN and should be polled again; false once it is
     * closed or the pty has hung up.
     */
    private suspend fun drainMaster(buffer: ByteArray): Boolean {
        while (true) {
            val n = synchronized(inputLock) {
                if (!fdOpen) {
                    READ_CLOSED
                } else {
                    try {
                        Os.read(masterFileDescriptor, buffer, 0, buffer.size)
                    } catch (e: InterruptedIOException) {
                        READ_INTERRUPTED
                    } catch (e: ErrnoException) {
                        // EAGAIN means the nonblocking fd has no data yet; EIO once the
                        // slave side is gone and EBADF once close() shut the fd both end it.
                        if (e.errno == OsConstants.EAGAIN) READ_AGAIN else READ_CLOSED
                    }
                }
            }
            when {
                n == READ_INTERRUPTED -> continue
                n == READ_AGAIN -> return true
                n == READ_CLOSED || n == 0 -> return false
                else -> outputChannel.send(buffer.copyOf(n))
            }
        }
    }

    /** Reaps the child and publishes its exit status. */
    private suspend fun waitForExit() {
        val status = nativeWaitPid(pid)
        startupScript?.delete()
        exitStatusFlow.value = waitStatusExitCode(status)
    }

    override suspend fun write(bytes: ByteArray) {
        writeMutex.withLock {
            var offset = 0
            while (offset < bytes.size) {
                if (closing) return
                val n = synchronized(inputLock) {
                    if (!fdOpen) {
                        WRITE_CLOSED
                    } else {
                        try {
                            Os.write(masterFileDescriptor, bytes, offset, bytes.size - offset)
                        } catch (e: InterruptedIOException) {
                            WRITE_RETRY
                        } catch (e: ErrnoException) {
                            when (e.errno) {
                                OsConstants.EAGAIN -> WRITE_FULL
                                OsConstants.EIO, OsConstants.EBADF -> WRITE_CLOSED
                                else -> throw IOException(
                                    "terminal write failed: ${Os.strerror(e.errno)}", e,
                                )
                            }
                        }
                    }
                }
                when {
                    n > 0 -> offset += n
                    n == WRITE_CLOSED -> return
                    else -> delay(WRITE_RETRY_DELAY_MS)
                }
            }
        }
    }

    override fun resize(columns: Int, rows: Int) {
        if (columns !in 1..MAX_WINDOW_SIZE || rows !in 1..MAX_WINDOW_SIZE) return
        synchronized(inputLock) {
            if (fdOpen) nativeSetWindowSize(masterFd, rows, columns)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        closing = true
        outputChannel.close()
        synchronized(inputLock) {
            if (fdOpen) {
                fdOpen = false
                runCatching { masterPfd.close() }
            }
        }
        // A poll(2) parked on the master does not notice the close above; ring the
        // wake pipe so the reader winds down now instead of sitting out the hangup.
        poller.ring()
        if (exitStatusFlow.value == null) {
            nativeKill(pid, OsConstants.SIGHUP)
            scope.launch {
                delay(FORCE_KILL_DELAY_MS)
                if (exitStatusFlow.value == null) nativeKill(pid, OsConstants.SIGKILL)
            }
        }
    }
}

/**
 * Parks the pty reader on poll(2) over the master fd and a wake pipe, so an idle
 * session wakes zero times; [ring] lets close() cut the wait short — closing the
 * master fd alone would not wake a poll(2) already parked on it.
 */
private class PtyPoller(master: FileDescriptor) {
    // pipe()[0] is the read end the reader parks on; pipe()[1] is the write end close() rings.
    private val pipe = Os.pipe()
    private val fds = arrayOf(
        StructPollfd().apply {
            fd = master
            events = OsConstants.POLLIN.toShort()
        },
        StructPollfd().apply {
            fd = pipe[0]
            events = OsConstants.POLLIN.toShort()
        },
    )
    private val wakeBuffer = ByteArray(64)

    /** Blocks until the master may have output or [ring] fired; retries on EINTR. */
    fun await() {
        while (true) {
            try {
                Os.poll(fds, -1)
            } catch (e: InterruptedIOException) {
                continue
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.EINTR) continue
                return
            }
            if (fds[1].revents.toInt() and OsConstants.POLLIN != 0) {
                // A pipe read returns every byte it is holding, so one call drains the wake end.
                runCatching { Os.read(pipe[0], wakeBuffer, 0, wakeBuffer.size) }
            }
            return
        }
    }

    /** Wakes a parked [await]; the reader then sees the closed fd and winds down. */
    fun ring() {
        runCatching { Os.write(pipe[1], WAKE_BYTE, 0, 1) }
    }

    fun close() {
        runCatching { Os.close(pipe[0]) }
        runCatching { Os.close(pipe[1]) }
    }

    private companion object {
        val WAKE_BYTE = byteArrayOf(1)
    }
}
