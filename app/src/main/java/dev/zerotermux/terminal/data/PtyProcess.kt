package dev.zerotermux.terminal.data

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.terminal.TerminalTransport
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
 * A [TerminalTransport] backed by a local pseudo-terminal. [PtyProcess.start]
 * execve()s the [LaunchSpec] in a child that leads its own session, so job
 * control, Ctrl+C and SIGWINCH behave like a real terminal; PRoot and the
 * other engines sit behind the same LaunchSpec and need no special casing.
 *
 * Output is read on an IO dispatcher thread and forwarded in chunks; the flow
 * completes when the pty hangs up. [exitStatus] reports the exit code, or
 * 128 + signal when the process was killed by one.
 */
internal class PtyProcess private constructor(
    fd: Int,
    /** The child's pid; the environment backend reads it for /proc run stats. */
    val pid: Int,
) : TerminalTransport {

    private val masterFd: Int = fd
    // Kept referenced for the object's lifetime: ParcelFileDescriptor's cleaner
    // would otherwise close the fd out from under the reader and writer.
    private val masterPfd: ParcelFileDescriptor = ParcelFileDescriptor.adoptFd(fd)
    private val masterFileDescriptor: FileDescriptor = masterPfd.fileDescriptor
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
        private const val READ_RETRY_DELAY_MS = 20L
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
            val pidOut = IntArray(1)
            val fd = nativeSpawn(
                executable = execField(spec.executable),
                arguments = ptyArgv(spec),
                environment = ptyEnv(spec),
                workingDirectory = execField(spec.workingDirectory),
                rows = rows,
                columns = columns,
                pidOut = pidOut,
            )
            if (fd < 0) throw IOException(Os.strerror(-fd))
            return try {
                PtyProcess(fd, pidOut[0])
            } catch (t: Throwable) {
                // The child is running but its master fd could not be wrapped.
                nativeKill(pidOut[0], OsConstants.SIGKILL)
                nativeWaitPid(pidOut[0])
                nativeClose(fd)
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
     * O_NONBLOCK (writes rely on EAGAIN), so an empty read parks the coroutine on
     * [delay] instead of a thread; [close] still shuts the fd so the loop ends at once.
     */
    private suspend fun readOutput() {
        val buffer = ByteArray(OUTPUT_READ_SIZE)
        try {
            while (!closing) {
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
                when (n) {
                    READ_INTERRUPTED -> continue
                    READ_AGAIN -> delay(READ_RETRY_DELAY_MS)
                    READ_CLOSED, 0 -> break
                    else -> outputChannel.send(buffer.copyOf(n))
                }
            }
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
            outputChannel.close()
        }
    }

    /** Reaps the child and publishes its exit status. */
    private suspend fun waitForExit() {
        val status = nativeWaitPid(pid)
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
        // Closing the channel releases a send parked on a full buffer; closing the fd
        // releases the blocking read parked on it. Either way the reader winds down.
        outputChannel.close()
        synchronized(inputLock) {
            if (fdOpen) {
                fdOpen = false
                runCatching { masterPfd.close() }
            }
        }
        if (exitStatusFlow.value == null) {
            nativeKill(pid, OsConstants.SIGHUP)
            scope.launch {
                delay(FORCE_KILL_DELAY_MS)
                if (exitStatusFlow.value == null) nativeKill(pid, OsConstants.SIGKILL)
            }
        }
    }
}
