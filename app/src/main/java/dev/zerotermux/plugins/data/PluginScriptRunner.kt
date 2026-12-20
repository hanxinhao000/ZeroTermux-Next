package dev.zerotermux.plugins.data

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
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
import dev.zerotermux.plugins.PluginUiUpdate
import dev.zerotermux.plugins.ScriptFailure
import dev.zerotermux.plugins.ScriptFailureKind
import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.runtime.data.ChrootLaunch
import dev.zerotermux.runtime.data.OutputBuffer
import dev.zerotermux.runtime.data.ProcessOutputDrain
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
 * An engine launched through su (chroot runtimes) runs as root, which the
 * app's own uid cannot signal: its kill goes through a fresh su on the same
 * stdin-script channel, verified against /proc afterwards.
 *
 * The process handling is plain JVM plus POSIX tools so unit tests can point
 * a [LaunchSpec] straight at `/bin/sh -c ...`.
 */
internal object PluginScriptRunner {

    private const val EXIT_POLL_MS = 50L
    private const val KILL_WAIT_MS = 5_000L
    private const val PIDFILE_WAIT_MS = 3_000L
    private const val PID_POLL_MS = 10L
    private const val READY_WAIT_MS = 5_000L
    private const val READY_POLL_MS = 10L
    private const val SIGNAL_TERM = 15
    private const val SIGNAL_KILL = 9
    private const val ROOT_KILL_TIMEOUT_MS = 10_000L
    private const val ROOT_KILL_VERIFY_MS = 3_000L
    private const val ROOT_KILL_OUTPUT_BYTES = 8 * 1024
    private const val CANCEL_WAIT_SLICE_MS = 500L

    /**
     * How long a cancelled background run may take to die before the runner stops
     * waiting on it: the TERM grace, then the root kill's own spawn timeout and
     * /proc verification, then the kill wait — every window the sweeps get.
     */
    private val CANCEL_TEARDOWN_NS = TimeUnit.MILLISECONDS.toNanos(
        PluginScriptProtocol.CANCEL_GRACE_MS +
            ROOT_KILL_TIMEOUT_MS + ROOT_KILL_VERIFY_MS + KILL_WAIT_MS,
    )

    /**
     * `sh -c` body: report our pid, shift it out of the arguments, exec the engine.
     * Where `setsid` exists the engine leads its own session, so killTree can still
     * find members that outlive it (reparented orphans keep the session id); without
     * it the exec falls back to the old behavior.
     */
    private const val SPAWN_SCRIPT =
        "echo \$\$ >\"\$1\"; shift; command -v setsid >/dev/null 2>&1 && exec setsid \"\$@\"; exec \"\$@\""

    /**
     * Background runs outlive the call that started them, so their waiters live on a
     * process-wide scope; the app's death ends them and the registry marks them interrupted.
     */
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Runs the encoded request [requestJson] under [spec]. [timeoutMs] must be positive;
     * [maxOutput] is the standard-output cap in bytes. Standard output is JSON Lines: event
     * lines reach [onEvent] as they arrive and the `ok` line becomes the response; `{"ui": ...}`
     * lines reach [onUi]. [onEvent] stays the last parameter so a trailing lambda still means
     * events. A failure to spawn the process throws [IOException] instead of
     * producing a [PluginScriptResult]. Cancelling the call kills the process tree before the
     * cancellation proceeds.
     */
    suspend fun run(
        spec: LaunchSpec,
        requestJson: String,
        timeoutMs: Long,
        maxOutput: Int = PluginScriptProtocol.DEFAULT_MAX_OUTPUT,
        onUi: (PluginUiUpdate) -> Unit = {},
        onEvent: (PluginScriptEvent) -> Unit = {},
    ): PluginScriptResult {
        require(timeoutMs > 0) { "timeoutMs must be positive" }
        require(maxOutput > 0) { "maxOutput must be positive" }
        return withContext(Dispatchers.IO) {
            val spawned = spawn(spec)
            writeRequestAsync(spawned.process, requestJson)
            val decoder = PluginScriptProtocol.StreamDecoder()
            val pipes = openPipes(spawned, maxOutput) { line ->
                decoder.feed(line, onUi, onEvent)
            }
            try {
                val timedOut = !awaitExit(spawned.process, timeoutMs)
                if (timedOut) {
                    killTree(spawned, force = false)
                    runInterruptible {
                        spawned.process.waitFor(PluginScriptProtocol.KILL_GRACE_MS, TimeUnit.MILLISECONDS)
                    }
                    // The engine may be gone while session members it orphaned are not.
                    if (spawned.mayHaveSurvivors) killTree(spawned, force = true)
                    awaitExit(spawned.process, KILL_WAIT_MS)
                }
                // A script can leave grandchildren holding the pipes open, so EOF
                // may never arrive; finish() drains whatever is buffered instead.
                finishReaders(pipes)
                noteKillFailure(spawned, pipes)
                PluginScriptProtocol.interpret(
                    exitCode = if (spawned.process.isAlive) -1 else spawned.process.exitValue(),
                    timedOut = timedOut,
                    stdoutOverflowed = pipes.lines.overflowed(),
                    decoder = decoder,
                    stderrTail = pipes.stderrTail.text(),
                )
            } catch (e: CancellationException) {
                killTree(spawned, force = true)
                spawned.killError?.let { e.addSuppressed(it) }
                waitAfterKill(spawned.process)
                // Nobody will finish the drains now; closing the pipes ends their poll loop.
                closePipes(spawned.process)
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
     * [PersistentScriptCall.events]; `{"ui": ...}` page updates reach
     * [PersistentScriptCall.uiEvents], [onUi] and [onEvent]. A process that exits or stays silent
     * past the deadline is killed like a timed-out call. [mayExitAfterAnswer] is for a page load:
     * the script may answer and end at once (it only keeps running to push updates), so a clean
     * exit with an answer is a ready call whose process is already gone, not an early exit.
     */
    suspend fun runPersistent(
        spec: LaunchSpec,
        requestJson: String,
        responseTimeoutMs: Long,
        mayExitAfterAnswer: Boolean = false,
        maxOutput: Int = PluginScriptProtocol.DEFAULT_MAX_OUTPUT,
        onUi: (PluginUiUpdate) -> Unit = {},
        onEvent: (PluginScriptEvent) -> Unit = {},
    ): PersistentScriptResult {
        require(responseTimeoutMs > 0) { "responseTimeoutMs must be positive" }
        require(maxOutput > 0) { "maxOutput must be positive" }
        return withContext(Dispatchers.IO) {
            val spawned = spawn(spec)
            writeRequestAsync(spawned.process, requestJson)
            val decoder = PluginScriptProtocol.StreamDecoder(eventsAfterResponse = true)
            val events = MutableSharedFlow<PluginScriptEvent>(extraBufferCapacity = 64)
            val uiEvents = MutableSharedFlow<PluginUiUpdate>(extraBufferCapacity = 64)
            val pipes = openPipes(spawned, maxOutput) { line ->
                decoder.feed(
                    line,
                    onUi = { update ->
                        uiEvents.tryEmit(update)
                        onUi(update)
                    },
                    onEvent = { event ->
                        events.tryEmit(event)
                        onEvent(event)
                    },
                )
            }
            var ready = false
            // Every failure below reads pipe output the drain threads may still be
            // collecting; they get the same bounded grace run() gives them so a fast
            // exit cannot lose its last lines. A recorded process-cleanup failure
            // rides the same tail into the log.
            suspend fun drainStderr() {
                pipes.stderr.finish()
                noteKillFailure(spawned, pipes)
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
                            PersistentScriptCall(spawned, events, uiEvents),
                        )
                    }
                    decoder.invalid != null -> {
                        killTree(spawned, force = true)
                        drainStderr()
                        PersistentScriptResult.Failed(
                            ScriptFailure(
                                ScriptFailureKind.InvalidJson,
                                stderrTail = pipes.stderrTail.text(),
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
                        if (spawned.mayHaveSurvivors) killTree(spawned, force = true)
                        awaitExit(spawned.process, KILL_WAIT_MS)
                        drainStderr()
                        PersistentScriptResult.Failed(
                            ScriptFailure(ScriptFailureKind.Timeout, stderrTail = pipes.stderrTail.text()),
                        )
                    }
                    else -> {
                        // The process exited before answering; whatever it printed still decodes
                        // through the normal rules so an `ok: false` reply survives. finish()
                        // drains both pipes: the response may have arrived just before the exit
                        // the poll noticed, newline or not.
                        finishReaders(pipes)
                        // This branch only runs once isAlive() reported dead, so
                        // exitValue() is safe; anything else would be a bug worth
                        // surfacing instead of papering over with a fake exit code.
                        val exitCode = spawned.process.exitValue()
                        if (mayExitAfterAnswer && exitCode == 0 && decoder.responded && decoder.invalid == null &&
                            !pipes.lines.overflowed()
                        ) {
                            ready = true
                            PersistentScriptResult.Ready(
                                decoder.response!!,
                                PersistentScriptCall(spawned, events, uiEvents),
                            )
                        } else {
                            PersistentScriptResult.Failed(
                                PluginScriptProtocol.exitedEarlyFailure(
                                    exitCode = exitCode,
                                    stdoutOverflowed = pipes.lines.overflowed(),
                                    decoder = decoder,
                                    stderrTail = pipes.stderrTail.text(),
                                ),
                            )
                        }
                    }
                }
            } catch (e: CancellationException) {
                killTree(spawned, force = true)
                spawned.killError?.let { e.addSuppressed(it) }
                waitAfterKill(spawned.process)
                // Nobody will finish the drains now; closing the pipes ends their poll loop.
                closePipes(spawned.process)
                throw e
            } finally {
                // A ready call keeps its pipes: the supervisor may keep writing, and closing
                // them here would SIGPIPE the process the caller just took ownership of.
                if (!ready) closePipes(spawned.process)
            }
        }
    }

    /**
     * Starts a resident script that emits JSON lines (such as `terminalStatus` updates)
     * without waiting for an `ok` handshake line. Returns a [PersistentScriptCall] whose
     * [PersistentScriptCall.close] ends the process tree; spawns on [Dispatchers.IO].
     */
    suspend fun startResident(
        spec: LaunchSpec,
        requestJson: String,
        maxOutput: Int = PluginScriptProtocol.DEFAULT_MAX_OUTPUT,
        onLine: (String) -> Unit,
    ): PersistentScriptCall = withContext(Dispatchers.IO) {
        require(maxOutput > 0) { "maxOutput must be positive" }
        val spawned = spawn(spec)
        writeRequestAsync(spawned.process, requestJson)
        openPipes(spawned, maxOutput, onLine)
        PersistentScriptCall(
            spawned = spawned,
            events = MutableSharedFlow(),
            uiEvents = MutableSharedFlow(),
        )
    }

    /**
     * Spawns [spec] for a run with no time limit — a user-triggered background operation.
     * The request goes to standard input as usual and standard output decodes as JSON
     * Lines exactly like [run]; the difference is that nothing here ever times out.
     * The returned [BackgroundScriptCall] carries the outcome once the process ends and
     * its [BackgroundScriptCall.cancel] sends SIGTERM, then SIGKILL after the cancel
     * grace period. Event lines reach [onEvent] and `{"ui": ...}` page updates reach
     * [onUi] as they arrive; [onEvent] stays the last parameter so a trailing lambda
     * still means events.
     */
    suspend fun startBackground(
        spec: LaunchSpec,
        requestJson: String,
        maxOutput: Int = PluginScriptProtocol.DEFAULT_MAX_OUTPUT,
        onUi: (PluginUiUpdate) -> Unit = {},
        onEvent: (PluginScriptEvent) -> Unit = {},
    ): BackgroundScriptCall {
        require(maxOutput > 0) { "maxOutput must be positive" }
        return withContext(Dispatchers.IO) {
            val spawned = spawn(spec)
            writeRequestAsync(spawned.process, requestJson)
            val decoder = PluginScriptProtocol.StreamDecoder()
            val pipes = openPipes(spawned, maxOutput) { line ->
                decoder.feed(line, onUi = onUi, onEvent = onEvent)
            }
            BackgroundScriptCall(spawned, decoder, pipes)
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

    /** Drains both pipes, side by side so one stuck pipe cannot double the delay. */
    private suspend fun finishReaders(pipes: ScriptPipes) =
        coroutineScope {
            val outDone = async { pipes.stdout.finish() }
            val errDone = async { pipes.stderr.finish() }
            outDone.await()
            errDone.await()
            // The drain ended: a last line without a newline is still an answer.
            pipes.lines.finish()
        }

    /**
     * Starts the two output drains of [spawned]: stdout into [LineSplitter] for the
     * decoder, stderr into a bounded tail. [onOverflow] fires once when stdout
     * passes [maxOutput]; it kills the tree like an over-cap script always did.
     */
    private fun openPipes(
        spawned: Spawned,
        maxOutput: Int,
        onLine: (String) -> Unit,
    ): ScriptPipes {
        val lines = LineSplitter(maxOutput, onOverflow = {
            killTree(spawned, force = true)
        }, onLine = onLine)
        val stderrTail = OutputBuffer(PluginScriptProtocol.STDERR_TAIL_BYTES, keepTail = true)
        return ScriptPipes(
            stdout = ProcessOutputDrain(spawned.process.inputStream, lines::accept).also { it.start() },
            stderr = ProcessOutputDrain(spawned.process.errorStream, stderrTail::accept).also { it.start() },
            lines = lines,
            stderrTail = stderrTail,
        )
    }

    /** Closes the process's pipes at teardown; a stream a drain already closed is fine. */
    private fun closePipes(process: Process) {
        closeQuietly(process.inputStream)
        closeQuietly(process.errorStream)
    }

    private fun closeQuietly(stream: InputStream) {
        try {
            stream.close()
        } catch (e: IOException) {
            // Teardown closes unconditionally: an already-closed or broken pipe is not an error.
        }
    }

    /**
     * A spawned engine plus its pid, learned from the wrapper's pid file, and the
     * [LaunchSpec] it came from — a spec fed to a root shell on stdin ran under su,
     * which decides how its processes can be signalled later. [treePids]
     * snapshots the whole descendant set the first time a kill needs it: once the
     * root exits its children reparent and can no longer be found through it.
     * [sessionMembers] covers what the snapshot cannot: the spawn wrapper puts the
     * engine in its own session via setsid, and reparenting does not change the
     * session id in /proc, so processes that outlive the root stay reachable —
     * as long as the engine actually became a session leader, which shows up here
     * as any process still carrying its pid as session id. [startTime] pins the
     * engine's /proc identity so a recycled pid cannot pass for it later.
     * [enginePidFile] is where the su shell reports the engine pid — the pid it
     * was about to `exec` — which the app-side /proc scan cannot discover under
     * su (SELinux hides magisk-domain processes and their pid is not a
     * descendant of the su client); it is read once into [enginePid] and
     * [engineStartTime] for the root kill script. [killError] keeps the first
     * process-cleanup failure seen on paths that have no report channel of
     * their own (an overflow kill on a drain thread, a background cancel's
     * grace-period sweep); callers with one read it back.
     */
    class Spawned(
        val process: Process,
        val pid: Long?,
        val spec: LaunchSpec,
        enginePidFile: File? = null,
    ) {
        private val startTime: Long? = pid?.let { procInfoOf(it)?.startTime }

        /** The engine's /proc start time, which with the pid identifies it across pid reuse. */
        val identityStartTime: Long? get() = startTime

        /**
         * The root-side engine identity the launch shell reported: its pid and
         * /proc start time, which together tell a live engine from a recycled
         * pid. Both null for non-su specs and when the shell never wrote them.
         */
        private val engineInfo: Pair<Long, Long?>? = enginePidFile?.let { engineInfoOf(it) }

        val enginePid: Long? get() = engineInfo?.first
        val engineStartTime: Long? get() = engineInfo?.second

        @Volatile
        var killError: IOException? = null
            private set

        fun recordKillError(error: IOException) {
            if (killError == null) killError = error
        }

        /**
         * Pids in the engine's session, empty when it never led one, when nothing
         * remains, where /proc is absent, or when the pid was recycled onto an
         * unrelated process. A session leader's sid equals its pid, so the
         * engine's own pid doubles as the session id to look for.
         */
        fun sessionMembers(): Set<Long> =
            if (pid != null && !rootPidRecycled()) membersOfSession(pid) else emptySet()

        /** Whether the engine or anything it spawned may still need a SIGKILL sweep. */
        val mayHaveSurvivors: Boolean
            get() = process.isAlive || sessionMembers().isNotEmpty() || enginePid != null

        /**
         * Whether [pid] now resolves to a different process than the one spawned —
         * only possible after the engine exited and the pid was recycled. Unknown
         * identity (no /proc, or the engine already gone) answers false.
         */
        fun rootPidRecycled(): Boolean {
            val pid = pid ?: return false
            val spawnedAt = startTime ?: return false
            val now = procInfoOf(pid) ?: return false
            return now.startTime != spawnedAt
        }

        val treePids: Set<Long> by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
            pid?.let { descendantsOf(it) + it }.orEmpty()
        }

        /** The engine's descendants as they are now; [treePids] is only the first scan. */
        fun liveTree(): Set<Long> = pid?.let { descendantsOf(it) + it }.orEmpty()

        /**
         * The engine's pid as a group to signal, when it leads a session (so also a
         * group) and is still the process spawned; empty otherwise. Signalling a group
         * the engine does not lead could reach the app's own processes.
         */
        fun groupToSignal(): List<Long> {
            if (pid == null || rootPidRecycled()) return emptyList()
            return if (procInfoOf(pid)?.sid == pid) listOf(pid) else emptyList()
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
        /** `{"ui": ...}` page-update lines the script pushes while it stays resident. */
        val uiEvents: SharedFlow<PluginUiUpdate>,
    ) {
        val alive: Boolean get() = spawned.process.isAlive

        private val onCloseHooks = CopyOnWriteArrayList<() -> Unit>()
        private val closedHooksRan = AtomicBoolean(false)

        /** Registers a cleanup callback run once when the process finishes or [close] runs. */
        internal fun addOnClose(hook: () -> Unit) {
            onCloseHooks.add(hook)
        }

        private fun runCloseHooks() {
            if (!closedHooksRan.compareAndSet(false, true)) return
            onCloseHooks.forEach { it() }
        }

        /**
         * Suspends until the process exits and returns its exit code; cancellation
         * interrupts the blocking wait.
         */
        suspend fun awaitExit(): Int = try {
            runInterruptible { spawned.process.waitFor() }
        } finally {
            runCloseHooks()
        }

        /**
         * Ends the whole process tree the way a timed-out call does; idempotent and
         * safe to call after the process already exited. Returns the first
         * process-cleanup failure the call saw — non-null means processes may have
         * survived, and the caller reports it rather than dropping it.
         */
        suspend fun close(): IOException? {
            return try {
                killTree(spawned, force = false)
                val exited = runInterruptible {
                    spawned.process.waitFor(PluginScriptProtocol.KILL_GRACE_MS, TimeUnit.MILLISECONDS)
                }
                // The engine may be gone while session members it orphaned are not.
                if (!exited || spawned.mayHaveSurvivors) killTree(spawned, force = true)
                awaitExit(spawned.process, KILL_WAIT_MS)
                closeQuietly(spawned.process.inputStream)
                closeQuietly(spawned.process.errorStream)
                spawned.killError
            } finally {
                runCloseHooks()
            }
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
        private val pipes: ScriptPipes,
    ) {
        private val cancelRequested = AtomicBoolean(false)

        /** When [cancel] ran, in [System.nanoTime] units; 0 while never cancelled. */
        @Volatile
        private var cancelStartedNanos = 0L

        private val done: Deferred<BackgroundScriptResult> = backgroundScope.async { finish() }

        suspend fun await(): BackgroundScriptResult = done.await()

        fun cancel() {
            if (done.isCompleted || !cancelRequested.compareAndSet(false, true)) return
            cancelStartedNanos = System.nanoTime()
            killTree(spawned, force = false)
            backgroundScope.launch {
                delay(PluginScriptProtocol.CANCEL_GRACE_MS)
                // The engine may be gone while session members it orphaned are not.
                if (spawned.mayHaveSurvivors) killTree(spawned, force = true)
            }
        }

        private suspend fun finish(): BackgroundScriptResult {
            // The wait is unbounded while the run is healthy; a cancel hands the
            // deadline to the kill sweeps — a process still alive after their
            // windows closed is a cleanup failure to report, not something to
            // wait on forever (a refused su used to hang the run silently).
            while (!awaitExit(spawned.process, CANCEL_WAIT_SLICE_MS)) {
                val cancelledAt = cancelStartedNanos
                if (cancelledAt != 0L && spawned.process.isAlive &&
                    System.nanoTime() - cancelledAt >= CANCEL_TEARDOWN_NS
                ) {
                    break
                }
            }
            // Same drain as run(): grandchildren may hold the pipes open, so EOF
            // may never arrive; finish() takes whatever is buffered.
            finishReaders(pipes)
            if (cancelRequested.get()) {
                // A su-rooted engine's tree dies through the root kill, whose grace
                // sweep may still be pending in cancel(); settle it here so the
                // verdict below sees the final state. Other engines keep the
                // background sweep's timing unchanged.
                if (spawned.spec.stdinScript != null && spawned.mayHaveSurvivors) {
                    killTree(spawned, force = true)
                }
                if (spawned.process.isAlive && spawned.killError == null) {
                    spawned.recordKillError(
                        IOException("process ${spawned.pid ?: "?"} survived cancellation"),
                    )
                }
                val killError = spawned.killError
                return if (killError != null) {
                    BackgroundScriptResult.Failed(
                        ScriptFailure(
                            ScriptFailureKind.KillFailed,
                            stderrTail = killError.message ?: killError.toString(),
                        ),
                    )
                } else {
                    BackgroundScriptResult.Cancelled
                }
            }
            return when (
                val result = PluginScriptProtocol.interpret(
                    exitCode = if (spawned.process.isAlive) -1 else spawned.process.exitValue(),
                    timedOut = false,
                    stdoutOverflowed = pipes.lines.overflowed(),
                    decoder = decoder,
                    stderrTail = pipes.stderrTail.text(),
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
        // The same root shell also reports the engine pid — the pid its `exec`
        // keeps — plus the /proc start time that pins it against reuse; the root
        // kill sweep reads the values back because the app's /proc cannot see
        // su-rooted processes at all. Spawned latches them before this file dies.
        val enginePidFile = if (spec.stdinScript != null) {
            File.createTempFile("zt-plugin-engine-", ".pid")
        } else {
            null
        }
        try {
            val stdinSpec = if (readyFile != null) {
                spec.copy(
                    stdinScript = markBeforeExec(
                        enginePidPreamble(enginePidFile!!) + spec.stdinScript!!,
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
                Spawned(process, readPid(pidFile), spec, enginePidFile)
            } catch (e: CancellationException) {
                // The pid read suspends; a cancel landing there must kill the engine
                // like a cancelled call does instead of leaving it running ownerless.
                val cancelled = Spawned(process, pidInFile(pidFile), spec, enginePidFile)
                killTree(cancelled, force = true)
                cancelled.killError?.let { e.addSuppressed(it) }
                waitAfterKill(process)
                throw e
            }
        } finally {
            pidFile.delete()
            readyFile?.delete()
            // The Spawned latches the pid and start time at construction, so the
            // file is dead weight from here on — kill scripts carry the values.
            enginePidFile?.delete()
        }
    }

    /**
     * The first line of every su stdin script: the root shell records its own pid
     * — the pid the script's trailing `exec` keeps — and that pid's /proc start
     * time into [file], where the root kill sweep can find it later.
     */
    private fun enginePidPreamble(file: File): String =
        "st=\$(awk '{sub(/.*\\) /,\"\"); print \$20}' /proc/\$\$/stat 2>/dev/null); " +
            "echo \$\$ \$st >${ChrootLaunch.shellQuote(file.absolutePath)}\n"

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
    private fun pidInFile(file: File): Long? = try {
        file.takeIf { it.isFile && it.length() > 0 }
            ?.readText()
            ?.trim()
            ?.toLongOrNull()
            ?.takeIf { it > 0 }
    } catch (_: IOException) {
        null
    }

    /**
     * The engine identity the su shell dropped into [file]: `<pid> <start time>`.
     * The pid must be positive; the start time may be absent where /proc does
     * not exist (macOS), in which case the root kill script cannot verify the
     * pid and skips the engine entirely.
     */
    private fun engineInfoOf(file: File): Pair<Long, Long?>? = try {
        file.takeIf { it.isFile && it.length() > 0 }
            ?.readText()
            ?.trim()
            ?.split(Regex("\\s+"))
            ?.let { fields ->
                fields.getOrNull(0)?.toLongOrNull()?.takeIf { it > 0 }
                    ?.let { it to fields.getOrNull(1)?.toLongOrNull() }
            }
    } catch (_: IOException) {
        null
    }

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
     * A spec fed to a root shell on stdin (every su spec sets [LaunchSpec.stdinScript])
     * ran under su: the engine and its children are root-owned, so the app's own
     * uid cannot signal them and the kill goes through a fresh su instead.
     */
    private fun killTree(spawned: Spawned, force: Boolean) {
        val su = spawned.spec.stdinScript != null
        // A script that loops (`while :; do sleep 5; done`) starts a new child between
        // the scan and the kill, and that child, reparented, keeps the output pipe open.
        // Freezing the engine first stops it spawning while the scan runs.
        if (force && !su && spawned.pid != null && !spawned.rootPidRecycled()) freeze(spawned.pid)
        // The ancestry snapshot misses children reparented before the first kill; the
        // fresh scan and the session sweep pick up what started since. A recycled pid
        // would make either point at an unrelated process's children, so all of them
        // are dropped once the engine's identity is gone.
        val pids = (if (spawned.rootPidRecycled()) emptySet() else spawned.treePids + spawned.liveTree()) +
            spawned.sessionMembers()
        // Where the engine leads its own group (setsid), one group signal reaches every
        // member, including the ones no scan has seen yet.
        val groups = spawned.groupToSignal()
        if (su) {
            // A su spec's engine is root-owned and invisible to the app's /proc
            // scan, so the sweep always goes through a fresh su — even with an
            // empty pid set, where only the recorded engine pid can still reach it.
            signalSessionAsRoot(spawned, pids, force)
            // The su client itself is app-owned; when its pid never reached the
            // pid file it is not in [pids], so the direct child is signalled here.
            destroyDirect(spawned.process, force)
            return
        }
        if (pids.isEmpty() && groups.isEmpty()) {
            // The pid never arrived: all that is left is the direct child handle.
            destroyDirect(spawned.process, force)
            return
        }
        signal(pids, if (force) SIGNAL_KILL else SIGNAL_TERM, groups)
    }

    /** SIGSTOP for [pid]; a stopped process still takes SIGKILL, and cannot start another child. */
    private fun freeze(pid: Long) {
        try {
            ProcessBuilder("kill", "-STOP", pid.toString()).redirectErrorStream(true).start().waitFor()
        } catch (_: IOException) {
            // The kill that follows still reaches what the scan finds.
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /**
     * Delivers the signal to [pids] through a root shell on the spec's own su
     * invocation: executable, arguments, environment and working directory are
     * reused, only the stdin script differs — `kill` commands instead of the
     * launch's. Feeding the script on stdin sidesteps the `-c` disagreement
     * between su implementations, exactly like the launch spec itself. A
     * SIGKILL is verified afterwards: the script itself re-checks the engine's
     * process group where /proc is visible to root, the app re-checks what it
     * can see, and either side reporting survivors — or a su that cannot run
     * at all — lands on [Spawned.killError] for the call's report channels.
     */
    private fun signalSessionAsRoot(spawned: Spawned, pids: Set<Long>, force: Boolean) {
        val spec = spawned.spec
        val signal = if (force) SIGNAL_KILL else SIGNAL_TERM
        // `2>/dev/null || :` keeps the script's exit status at zero when kill
        // meets pids that already died or an empty list, so a non-zero exit
        // below means su, the shell or the survivor check itself failed —
        // liveness is then decided inside the script, not by kill's complaints.
        val script = buildString {
            if (pids.isNotEmpty()) {
                append("kill -$signal ").append(pids.joinToString(" "))
                    .append(" 2>/dev/null || :\n")
            }
            append(engineKillScript(spawned, signal, verify = force))
        }
        if (script.isEmpty()) {
            // Neither the pid set nor the engine identity named anything: all
            // that is left is the direct child handle.
            destroyDirect(spawned.process, force)
            return
        }
        val su = try {
            ProcessBuilder(listOf(spec.executable) + spec.arguments)
                .apply {
                    environment().putAll(spec.environment)
                    directory(File(spec.workingDirectory))
                    redirectErrorStream(true)
                }
                .start()
        } catch (e: IOException) {
            spawned.recordKillError(
                IOException("cannot start su for the process kill: ${e.message}", e),
            )
            return
        }
        val output = OutputBuffer(ROOT_KILL_OUTPUT_BYTES, keepTail = true)
        val drain = ProcessOutputDrain(su.inputStream, output::accept).also { it.start() }
        su.feedStdinScript(spec.copy(stdinScript = script), closeAfter = true)
        val exited = try {
            su.waitFor(ROOT_KILL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            su.destroyForcibly()
            drain.finish()
            spawned.recordKillError(IOException("interrupted during the process kill", e))
            return
        }
        if (!exited) {
            su.destroyForcibly()
            drain.finish()
            spawned.recordKillError(
                IOException("su did not finish the process kill within ${ROOT_KILL_TIMEOUT_MS}ms"),
            )
            return
        }
        drain.finish()
        if (su.exitValue() != 0) {
            val tail = output.text().trim()
            spawned.recordKillError(
                IOException(
                    "su kill script failed (exit ${su.exitValue()})" +
                        if (tail.isEmpty()) "" else ": $tail",
                ),
            )
            return
        }
        if (force && !sessionGone(spawned, pids)) {
            val tail = output.text().trim()
            spawned.recordKillError(
                IOException(
                    "processes survived the root kill" +
                        if (tail.isEmpty()) "" else ": $tail",
                ),
            )
        }
    }

    /**
     * The root-side half of the sweep, empty for non-su specs and for engines
     * whose identity never arrived. [Spawned.enginePid] and
     * [Spawned.engineStartTime] are inlined so the script stands alone — the
     * rendezvous file is already gone by kill time. The script signals the
     * engine — by process group when it leads one (ruri setsids, so
     * pgid == sid == pid and one kill reaches every member including reparented
     * orphans), by plain pid otherwise. The recorded start time pins the pid
     * against reuse, and a zombie counts as gone. With [verify] the script then
     * re-scans /proc for surviving group members or the engine itself and exits
     * non-zero — the only liveness check that can see magisk-domain processes,
     * which the app's own /proc cannot.
     */
    private fun engineKillScript(spawned: Spawned, signal: Int, verify: Boolean): String {
        val ep = spawned.enginePid ?: return ""
        val es = spawned.engineStartTime ?: return ""
        // awk strips through the comm's last ") " so $1=state $2=ppid $3=pgrp
        // $4=session ... $20=starttime on every /proc stat it reads.
        return buildString {
            append("ep=$ep; es=$es\n")
            append("if [ -r /proc/\$ep/stat ]; then\n")
            append("  set -- \$(awk '{sub(/.*\\) /,\"\"); print \$1, \$3, \$4, \$20}' /proc/\$ep/stat 2>/dev/null)\n")
            append("  if [ \"\$4\" = \"\$es\" ] && [ \"\$1\" != \"Z\" ] && [ \"\$1\" != \"X\" ]; then\n")
            append("    if [ \"\$2\" = \"\$ep\" ] && [ \"\$3\" = \"\$ep\" ]; then\n")
            append("      kill -$signal -- \"-\$ep\" 2>/dev/null || :\n")
            append("    else\n")
            append("      kill -$signal \"\$ep\" 2>/dev/null || :\n")
            append("    fi\n")
            append("  fi\n")
            append("fi\n")
            if (verify) {
                append("sleep 2\n")
                append("alive=\n")
                append("if awk -v ep=\"\$ep\" '{sub(/.*\\) /,\"\"); if (\$3==ep && \$1!=\"Z\" && \$1!=\"X\") {f=1; exit}} END{exit(f?0:1)}' /proc/[0-9]*/stat 2>/dev/null; then alive=1; fi\n")
                append("if [ -r /proc/\$ep/stat ]; then\n")
                append("  set -- \$(awk '{sub(/.*\\) /,\"\"); print \$1, \$20}' /proc/\$ep/stat 2>/dev/null)\n")
                append("  if [ \"\$2\" = \"\$es\" ] && [ \"\$1\" != \"Z\" ] && [ \"\$1\" != \"X\" ]; then alive=1; fi\n")
                append("fi\n")
                append("if [ -n \"\$alive\" ]; then echo 'processes survived the root kill' >&2; exit 1; fi\n")
            }
        }
    }

    /**
     * Whether every signalled pid and session member is gone, polled briefly so
     * the reaper can collect the SIGKILLed before the verdict lands. A zombie
     * counts as gone — what remains is its parent's reap, not live work.
     */
    private fun sessionGone(spawned: Spawned, pids: Set<Long>): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ROOT_KILL_VERIFY_MS)
        while (true) {
            val alive = pids.any { pidAlive(it) } ||
                spawned.sessionMembers().any { pidAlive(it) }
            if (!alive) return true
            if (System.nanoTime() >= deadline) return false
            try {
                Thread.sleep(EXIT_POLL_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
    }

    /** Whether [pid] still runs: absent from /proc, or a zombie awaiting its parent's reap. */
    private fun pidAlive(pid: Long): Boolean {
        if (!File("/proc/$pid").isDirectory) return false
        val info = procInfoOf(pid) ?: return true
        return info.state != 'Z' && info.state != 'X'
    }

    /** Appends a recorded cleanup failure to the diagnostic tail the failure result carries to the log. */
    private fun noteKillFailure(spawned: Spawned, pipes: ScriptPipes) {
        val error = spawned.killError ?: return
        val text = "process cleanup failed: ${error.message ?: error.javaClass.simpleName}\n"
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        pipes.stderrTail.accept(bytes, 0, bytes.size)
    }

    /**
     * Ends what a previous app process left running: the process [pid] started at
     * [startTime] (its /proc identity), its descendants and its session. Does nothing when
     * the pid now belongs to another process. Engines run under su are root-owned and out
     * of reach here, as for any app-uid sweep.
     */
    internal fun killLeftover(pid: Long, startTime: Long?) {
        val info = procInfoOf(pid) ?: return
        if (startTime != null && info.startTime != startTime) return
        val pids = descendantsOf(pid) + membersOfSession(pid) + pid
        signal(pids, SIGNAL_KILL, if (info.sid == pid) listOf(pid) else emptyList())
    }

    /**
     * Delivers [signal] to every pid in one `kill` invocation; missing pids are ignored.
     * Each of [groups] is a process group id whose members all get the signal.
     */
    private fun signal(pids: Collection<Long>, signal: Int, groups: Collection<Long> = emptyList()) {
        val targets = pids.map { it.toString() } + groups.map { "-$it" }
        // "--" keeps the negative group ids from being read as options.
        val separator = if (groups.isEmpty()) emptyList() else listOf("--")
        try {
            ProcessBuilder(listOf("kill", "-$signal") + separator + targets)
                .redirectErrorStream(true)
                .start()
                .waitFor()
        } catch (_: IOException) {
            // Best-effort cleanup signal; processes may have already exited.
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun destroyDirect(process: Process, force: Boolean) {
        if (force) process.destroyForcibly() else process.destroy()
    }

    private fun waitAfterKill(process: Process) {
        try {
            process.waitFor(KILL_WAIT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /** Pids whose parent is [root], found by walking the process table breadth-first. */
    private fun descendantsOf(root: Long): Set<Long> {
        val table = processTable() ?: return emptySet()
        val children = HashMap<Long, MutableList<Long>>()
        table.forEach { (pid, info) -> children.getOrPut(info.ppid) { mutableListOf() }.add(pid) }
        val found = LinkedHashSet<Long>()
        val queue = ArrayDeque(children[root].orEmpty())
        while (queue.isNotEmpty()) {
            val pid = queue.removeFirst()
            if (found.add(pid)) queue.addAll(children[pid].orEmpty())
        }
        return found
    }

    /** One process's /proc row, or null where /proc or the pid is absent. */
    private fun procInfoOf(pid: Long): ProcInfo? {
        val proc = File("/proc")
        if (!proc.isDirectory) return null
        val stat = try {
            File(proc, "$pid/stat").readText()
        } catch (_: IOException) {
            return null
        }
        return procInfoFromStat(stat)
    }

    /** Pids whose session id is [sid]; orphans reparented to init keep it. */
    private fun membersOfSession(sid: Long): Set<Long> {
        val table = processTable() ?: return emptySet()
        return table.filterValues { it.sid == sid }.keys
    }

    /** One row of the process table: the parent pid, session id, start time and state. */
    private class ProcInfo(val ppid: Long, val sid: Long, val startTime: Long, val state: Char)

    /**
     * pid -> (ppid, session id, start time, state) for every visible process:
     * read straight out of /proc where it exists (Android and Linux), falling
     * back to `ps` elsewhere (macOS). The ps fallback has no session or state
     * columns, so sid stays -1 and state unknown there — session sweeps find
     * nothing and liveness checks answer from /proc alone.
     */
    private fun processTable(): Map<Long, ProcInfo>? {
        val proc = File("/proc")
        if (proc.isDirectory) return readProcTable(proc) ?: readPsTable()
        return readPsTable()
    }

    private fun readProcTable(proc: File): Map<Long, ProcInfo>? {
        val table = HashMap<Long, ProcInfo>()
        for (entry in proc.listFiles().orEmpty()) {
            val pid = entry.name.toLongOrNull() ?: continue
            // stat looks like "1234 (cmd name) S 1 1234 ..."; the comm field may
            // itself contain spaces and parentheses, so parse after the last ')'.
            val stat = try {
                entry.resolve("stat").readText()
            } catch (_: IOException) {
                continue
            }
            val info = procInfoFromStat(stat) ?: continue
            table[pid] = info
        }
        return table
    }

    /**
     * state(3) ppid(4) pgrp(5) session(6) ... starttime(22): after the comm's ')'
     * the split fields start at state, so state is index 0, ppid index 1, session
     * index 3 and starttime index 19. starttime identifies a process across pid
     * reuse; state tells a zombie awaiting reap from live work.
     */
    private fun procInfoFromStat(stat: String): ProcInfo? {
        val close = stat.lastIndexOf(')')
        if (close < 0) return null
        val fields = stat.substring(close + 1).trim().split(Regex("\\s+"))
        val state = fields.getOrNull(0)?.firstOrNull() ?: return null
        val ppid = fields.getOrNull(1)?.toLongOrNull() ?: return null
        val sid = fields.getOrNull(3)?.toLongOrNull() ?: return null
        val startTime = fields.getOrNull(19)?.toLongOrNull() ?: return null
        return ProcInfo(ppid, sid, startTime, state)
    }

    private fun readPsTable(): Map<Long, ProcInfo>? {
        val output = try {
            // The header line and blank lines fail the numeric parse and are skipped.
            ProcessBuilder("ps", "-A", "-o", "pid,ppid")
                .redirectErrorStream(true)
                .start()
                .inputStream.bufferedReader()
                .readText()
        } catch (_: IOException) {
            return null
        }
        val table = HashMap<Long, ProcInfo>()
        for (line in output.lineSequence()) {
            val fields = line.trim().split(Regex("\\s+"))
            if (fields.size < 2) continue
            val pid = fields[0].toLongOrNull() ?: continue
            val ppid = fields[1].toLongOrNull() ?: continue
            table[pid] = ProcInfo(ppid, sid = -1, startTime = -1, state = '?')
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
     * The drained output side of one spawned script: [stdout] feeds [lines] for
     * the decoder and [stderr] feeds [stderrTail]. Both drains are
     * [ProcessOutputDrain]s — they poll instead of blocking so a descendant
     * holding the pipes cannot strand the last bytes.
     */
    class ScriptPipes(
        val stdout: ProcessOutputDrain,
        val stderr: ProcessOutputDrain,
        val lines: LineSplitter,
        val stderrTail: OutputBuffer,
    )

    /**
     * Splits the bytes a [ProcessOutputDrain] delivers into lines for [onLine]:
     * bytes accumulate until a `\n` and each complete line goes out at once; a
     * trailing line without a newline is delivered by [finish] once the drain
     * ends — at pipe close, or when the process exited and its pipes are done.
     * The byte count is capped at [limit] — past it [onOverflow] fires once and
     * further lines are dropped while the drain keeps running so a runaway
     * script cannot block on a full buffer. `\n` never occurs inside a
     * multi-byte UTF-8 sequence, so splitting on it cannot cut a character in
     * half.
     */
    class LineSplitter(
        private val limit: Int,
        private val onOverflow: (() -> Unit)? = null,
        private val onLine: (String) -> Unit,
    ) {
        private val pending = ByteArrayOutputStream()
        private var total = 0
        private var overflowed = false

        @Synchronized
        fun accept(chunk: ByteArray, offset: Int, length: Int) {
            var start = offset
            val end = offset + length
            for (i in offset until end) {
                if (chunk[i] != '\n'.code.toByte()) continue
                emit(chunk, start, i)
                start = i + 1
            }
            if (start < end) append(chunk, start, end)
        }

        /** The drain ended: a last line without a newline is still an answer. */
        @Synchronized
        fun finish() {
            if (pending.size() > 0 && !overflowed) {
                onLine(String(pending.toByteArray(), StandardCharsets.UTF_8))
            }
            pending.reset()
        }

        @Synchronized
        fun overflowed(): Boolean = overflowed

        private fun append(chunk: ByteArray, from: Int, to: Int) {
            if (overflowed) return
            total += to - from
            if (total > limit) {
                overflowed = true
                pending.reset()
                onOverflow?.invoke()
            } else {
                pending.write(chunk, from, to - from)
            }
        }

        private fun emit(chunk: ByteArray, from: Int, to: Int) {
            if (overflowed) return
            total += to - from + 1 // the newline itself counts toward the cap
            if (total > limit) {
                overflowed = true
                pending.reset()
                onOverflow?.invoke()
            } else {
                pending.write(chunk, from, to - from)
                onLine(String(pending.toByteArray(), StandardCharsets.UTF_8))
                pending.reset()
            }
        }
    }

}
