package dev.zerotermux.app

import dev.zerotermux.plugins.region.RegionCallOrigin
import android.content.Context
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.environment.data.EnvironmentBackend
import dev.zerotermux.environment.data.EnvironmentListing
import dev.zerotermux.environment.data.RuntimeProfiles
import dev.zerotermux.environment.profileFor
import dev.zerotermux.mcp.McpCommandResult
import dev.zerotermux.mcp.McpCommandSource
import dev.zerotermux.mcp.McpFailReason
import dev.zerotermux.mcp.McpKeyStroke
import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpProgress
import dev.zerotermux.mcp.McpProgressSink
import dev.zerotermux.mcp.McpSession
import dev.zerotermux.mcp.McpSessionKind
import dev.zerotermux.mcp.McpSpecialKey
import dev.zerotermux.mcp.McpToolError
import dev.zerotermux.mcp.data.McpSessionOps
import dev.zerotermux.ssh.SshConnection
import dev.zerotermux.ssh.SshPreviewSession
import dev.zerotermux.ssh.data.SshSessions
import dev.zerotermux.terminal.ObservableTransport
import dev.zerotermux.terminal.SessionObserver
import dev.zerotermux.terminal.SessionObserverEnd
import dev.zerotermux.terminal.TerminalScreenText
import dev.zerotermux.terminal.agentStepOutputLines
import dev.zerotermux.terminal.data.RealSessions
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The session operations MCP exposes, over the same session records the interface lists
 * and the same transports the terminal surface attaches. Local sessions come from the
 * shared [EnvironmentBackend] snapshot and their processes from [RealSessions]; SSH
 * sessions come from the process-wide [SshSessions] host, so a session the app opened
 * answers MCP calls even while no terminal page is on screen.
 *
 * Screen text is not borrowed from the view model's workspace: each call attaches a
 * [SessionObserver] to the session's transport — the same fan-out the web terminal uses —
 * replays its retained output into a [TerminalScreenText], and reads the model back. A
 * session with no real process (files not on the device, a spawn that failed)
 * has no transport to observe and answers [McpFailReason.Unavailable] rather than an
 * invented screen. Input takes the same route — observer writes queue on the transport's
 * ordered path — and `runCommand` reuses the terminal agent's end-marker wait, so a
 * command behaves identically whether the AI or an MCP client sent it.
 */
internal class AppMcpSessionOps(
    private val backend: EnvironmentBackend,
    /**
     * The session's observable transport. With [spawn] false only an already-running
     * process answers — the read-only path must not start shells; with true the session
     * host may spawn the process the record was waiting for, like the terminal page's
     * first attach does.
     */
    private val transportFor: suspend (TerminalSession, LinuxEnvironment, Boolean) -> ObservableTransport?,
    /** The live SSH session records, as `SshSessionHost.records` publishes them. */
    private val sshSessions: () -> List<SshPreviewSession>,
    private val sshTransportFor: (String) -> ObservableTransport?,
    private val closeSshSession: (String) -> Unit,
    private val scope: CoroutineScope,
    /** How long [screen] waits for output still in flight before reading the model. */
    private val screenSettleMs: Long = SCREEN_SETTLE_MS,
    /** Test hook for the command end marker; production keeps the per-instance default. */
    private val endMarkerFactory: (() -> String)? = null,
) : McpSessionOps {

    override suspend fun list(): McpOpResult<List<McpSession>> = McpOpResult.Ok(sessions())

    override suspend fun screen(sessionKey: String): McpOpResult<String> {
        val found = resolve(sessionKey) ?: return notFound(sessionKey)
        val transport = transport(found, spawn = false) ?: return noProcess(sessionKey)
        val screen = SessionScreen(transport.attachObserver(), scope)
        try {
            if (screenSettleMs > 0) delay(screenSettleMs)
            return McpOpResult.Ok(screen.screen())
        } finally {
            screen.close()
        }
    }

    override suspend fun open(environmentId: Long, title: String?): McpOpResult<McpSession> {
        val snapshot = backend.snapshot.value
        if (snapshot.environments.none { it.id == environmentId }) {
            return McpOpResult.Failed(McpToolError.NotFound("environment $environmentId"))
        }
        val sessionId = backend.newSession(environmentId, title, RegionCallOrigin.Mcp)
            ?: return McpOpResult.Failed(
                McpToolError.Failed(
                    McpFailReason.Unavailable,
                    "the environment cannot open a session right now",
                ),
            )
        val record = backend.snapshot.value.terminals.firstOrNull { it.id == sessionId }
            ?: return McpOpResult.Failed(
                McpToolError.Failed(McpFailReason.Unknown, "the new session is not listed yet"),
            )
        return McpOpResult.Ok(record.toMcp())
    }

    override suspend fun close(sessionKey: String): McpOpResult<Unit> {
        val found = resolve(sessionKey) ?: return notFound(sessionKey)
        when {
            found.local != null -> backend.closeSession(found.local.id)
            found.ssh != null -> closeSshSession(found.key)
        }
        return McpOpResult.Ok(Unit)
    }

    override suspend fun sendKeys(sessionKey: String, strokes: List<McpKeyStroke>): McpOpResult<Unit> {
        val found = resolve(sessionKey) ?: return notFound(sessionKey)
        val transport = transport(found, spawn = true) ?: return noProcess(sessionKey)
        if (!alive(found, transport)) return ended(found)
        val observer = transport.attachObserver()
        try {
            val bytes = strokeBytes(strokes)
            val written = withTimeoutOrNull(WRITE_TIMEOUT_MS) { observer.write(bytes) } != null
            return if (written) {
                McpOpResult.Ok(Unit)
            } else {
                McpOpResult.Failed(
                    McpToolError.Failed(McpFailReason.Io, "the session did not accept the input"),
                )
            }
        } finally {
            observer.close()
        }
    }

    override suspend fun runCommand(
        sessionKey: String,
        command: String,
        timeoutMs: Long,
        source: McpCommandSource,
        progress: McpProgressSink?,
    ): McpOpResult<McpCommandResult> {
        val found = resolve(sessionKey) ?: return notFound(sessionKey)
        val transport = transport(found, spawn = true) ?: return noProcess(sessionKey)
        if (!alive(found, transport)) return ended(found)
        val screen = SessionScreen(transport.attachObserver(), scope)
        try {
            val marker = newEndMarker()
            if (!screen.writeOrTimeout(command.toByteArray(StandardCharsets.UTF_8))) {
                return inputRefused()
            }
            // The echo round-trip is asynchronous; a short settle keeps the `before`
            // snapshot honest about which line the command landed on.
            delay(COMMAND_ECHO_MS)
            val before = screen.screen()
            if (!screen.writeOrTimeout(ENTER)) return inputRefused()
            if (!screen.writeOrTimeout("echo ${marker}\$?".toByteArray(StandardCharsets.UTF_8))) {
                return inputRefused()
            }
            if (!screen.writeOrTimeout(ENTER)) return inputRefused()
            return awaitCommand(screen, found, transport, before, command, marker, timeoutMs, progress)
        } finally {
            screen.close()
        }
    }

    // -- shared resolution -------------------------------------------------------

    /** Every open session MCP lists: local environment sessions, then SSH sessions. */
    private fun sessions(): List<McpSession> {
        val snapshot = backend.snapshot.value
        return snapshot.terminals.map { it.toMcp() } + sshSessions().map { it.toMcp() }
    }

    /**
     * The session [key] names, with the record object-bound calls need. Local keys are the
     * session record's numeric id as text; SSH keys are the session host's own ids, so the
     * two spaces cannot collide.
     */
    private fun resolve(key: String): Found? {
        val snapshot = backend.snapshot.value
        snapshot.terminals.firstOrNull { it.id.toString() == key }?.let { record ->
            val environment = snapshot.environments.firstOrNull { it.id == record.environmentId }
            return Found(key, record, environment, null)
        }
        sshSessions().firstOrNull { it.id == key }?.let { record ->
            return Found(key, null, null, record)
        }
        return null
    }

    /**
     * The transport [found]'s screen and input go through. Local sessions may spawn their
     * process on demand when [spawn] is set; SSH transports already exist for every listed
     * record. Null means no real process can carry the session.
     */
    private suspend fun transport(found: Found, spawn: Boolean): ObservableTransport? =
        when {
            found.local != null -> {
                val environment = found.environment ?: return null
                transportFor(found.local, environment, spawn)
            }
            else -> sshTransportFor(found.key)
        }

    /**
     * Whether [found] can still take input: the process must be running and, for SSH,
     * the record must read connected — a reconnecting or dropped session would swallow
     * keystrokes into a dead channel.
     */
    private fun alive(found: Found, transport: ObservableTransport): Boolean {
        if (transport.exitStatus.value != null) return false
        if (found.ssh != null) {
            return sshSessions().firstOrNull { it.id == found.key }?.connection ==
                SshConnection.Connected
        }
        return true
    }

    private fun <T> notFound(key: String): McpOpResult<T> =
        McpOpResult.Failed(McpToolError.NotFound("session $key"))

    private fun <T> noProcess(key: String): McpOpResult<T> =
        McpOpResult.Failed(
            McpToolError.Failed(McpFailReason.Unavailable, "session $key has no running process"),
        )

    private fun <T> ended(found: Found): McpOpResult<T> = McpOpResult.Failed(
        McpToolError.Failed(
            McpFailReason.Unavailable,
            if (found.ssh != null) {
                "the ssh session is not connected"
            } else {
                "the session's process has ended"
            },
        ),
    )

    private fun <T> inputRefused(): McpOpResult<T> = McpOpResult.Failed(
        McpToolError.Failed(McpFailReason.Io, "the session did not accept the input"),
    )

    private fun <T> commandSessionEnded(): McpOpResult<T> = McpOpResult.Failed(
        McpToolError.Failed(McpFailReason.Unavailable, "the session ended while the command ran"),
    )

    private fun <T> outputOverflowed(): McpOpResult<T> = McpOpResult.Failed(
        McpToolError.Failed(McpFailReason.Io, "the session's output outgrew the command tracker"),
    )

    // -- command running ----------------------------------------------------------

    private val markerToken = System.nanoTime().toString(36)
    private val markerSeq = AtomicInteger()

    /** Unique per command under its own prefix, so an AI marker in scrollback cannot match. */
    private fun newEndMarker(): String =
        endMarkerFactory?.invoke()
            ?: "__ZT_MCP_END_${markerSeq.incrementAndGet()}_${markerToken}_"

    /**
     * Waits for the command's end marker the way the terminal agent does: the marker's
     * `$?` digit is the exit status, and a marker that never arrives means the command
     * still holds the terminal — interrupted with ^C after [timeoutMs] so the session is
     * left at a prompt. A session that dies mid-wait fails instead of hanging.
     */
    private suspend fun awaitCommand(
        screen: SessionScreen,
        found: Found,
        transport: ObservableTransport,
        before: String,
        command: String,
        marker: String,
        timeoutMs: Long,
        progress: McpProgressSink?,
    ): McpOpResult<McpCommandResult> {
        val done = Regex("(" + Regex.escape(marker) + ")(\\d+)")
        val started = System.nanoTime()
        val totalNs = timeoutMs * NANOS_PER_MS
        val deadline = started + totalNs
        var lastBeat = started
        while (true) {
            val text = screen.screen()
            val match = done.find(text)
            if (match != null) {
                return McpOpResult.Ok(
                    McpCommandResult(
                        exitCode = match.groupValues[2].toIntOrNull(),
                        output = agentStepOutputLines(before, text, command, marker),
                        timedOut = false,
                    ),
                )
            }
            when (screen.streamEnd) {
                SessionObserverEnd.SessionEnded -> return commandSessionEnded()
                SessionObserverEnd.Overflowed -> return outputOverflowed()
                else -> Unit
            }
            if (!alive(found, transport)) return commandSessionEnded()
            val now = System.nanoTime()
            if (now >= deadline) {
                screen.writeOrTimeout(INTERRUPT)
                delay(INTERRUPT_SETTLE_MS)
                val after = screen.screen()
                return McpOpResult.Ok(
                    McpCommandResult(
                        exitCode = null,
                        output = agentStepOutputLines(before, after, command, marker),
                        timedOut = true,
                    ),
                )
            }
            if (progress != null && now - lastBeat >= PROGRESS_MS) {
                lastBeat = now
                progress.report(
                    McpProgress(
                        fraction = if (totalNs > 0) {
                            ((now - started).toDouble() / totalNs).coerceIn(0.0, 1.0)
                        } else {
                            null
                        },
                        message = null,
                    ),
                )
            }
            delay(OUTPUT_POLL_MS)
        }
    }

    /** The strokes flattened to the bytes a terminal would receive, in order. */
    private fun strokeBytes(strokes: List<McpKeyStroke>): ByteArray {
        val out = ByteArrayOutputStream()
        strokes.forEach { stroke ->
            when (stroke) {
                is McpKeyStroke.Text -> out.write(stroke.text.toByteArray(StandardCharsets.UTF_8))
                is McpKeyStroke.Key -> out.write(keyBytes(stroke.key))
            }
        }
        return out.toByteArray()
    }

    /**
     * The byte sequence each special key sends: control bytes for the ^C-style keys and
     * the common CSI encodings for the editing keys — what shells and most full-screen
     * programs accept.
     */
    private fun keyBytes(key: McpSpecialKey): ByteArray = when (key) {
        McpSpecialKey.Enter -> byteArrayOf(0x0D)
        McpSpecialKey.Escape -> byteArrayOf(0x1B)
        McpSpecialKey.Tab -> byteArrayOf(0x09)
        McpSpecialKey.Backspace -> byteArrayOf(0x7F)
        McpSpecialKey.Delete -> "\u001B[3~".toByteArray(StandardCharsets.US_ASCII)
        McpSpecialKey.Up -> "\u001B[A".toByteArray(StandardCharsets.US_ASCII)
        McpSpecialKey.Down -> "\u001B[B".toByteArray(StandardCharsets.US_ASCII)
        McpSpecialKey.Right -> "\u001B[C".toByteArray(StandardCharsets.US_ASCII)
        McpSpecialKey.Left -> "\u001B[D".toByteArray(StandardCharsets.US_ASCII)
        McpSpecialKey.PageUp -> "\u001B[5~".toByteArray(StandardCharsets.US_ASCII)
        McpSpecialKey.PageDown -> "\u001B[6~".toByteArray(StandardCharsets.US_ASCII)
        McpSpecialKey.Home -> "\u001B[H".toByteArray(StandardCharsets.US_ASCII)
        McpSpecialKey.End -> "\u001B[F".toByteArray(StandardCharsets.US_ASCII)
        McpSpecialKey.CtrlC -> byteArrayOf(0x03)
        McpSpecialKey.CtrlD -> byteArrayOf(0x04)
        McpSpecialKey.CtrlZ -> byteArrayOf(0x1A)
        McpSpecialKey.CtrlL -> byteArrayOf(0x0C)
    }

    // -- mapping -----------------------------------------------------------------

    private fun TerminalSession.toMcp(): McpSession = McpSession(
        id = id.toString(),
        kind = McpSessionKind.Environment,
        environmentId = environmentId,
        sshHostId = null,
        number = number,
        directory = directory,
        title = title,
        lastCommand = lastCommand,
        runningProgram = runningProgram,
        exitCode = exitCode,
        connection = null,
        openedAt = null,
        lastActiveAt = lastActiveAt,
    )

    private fun SshPreviewSession.toMcp(): McpSession = McpSession(
        id = id,
        kind = McpSessionKind.Ssh,
        environmentId = null,
        sshHostId = hostId,
        number = number,
        directory = null,
        title = null,
        lastCommand = null,
        runningProgram = null,
        exitCode = null,
        connection = connection.wireName,
        openedAt = openedAt,
        lastActiveAt = null,
    )

    private val SshConnection.wireName: String
        get() = when (this) {
            SshConnection.Connected -> "connected"
            is SshConnection.Reconnecting -> "reconnecting"
            SshConnection.Disconnected -> "disconnected"
            SshConnection.Ended -> "ended"
        }

    /** A resolved session: its key plus whichever record object-bound calls need. */
    private class Found(
        val key: String,
        val local: TerminalSession?,
        val environment: LinuxEnvironment?,
        val ssh: SshPreviewSession?,
    )

    /**
     * One session's screen model, fed by an attached [SessionObserver]: the snapshot
     * replays the retained output, the live stream keeps it current, and the size reports
     * keep wrapping honest. Reads and feeds share [lock] — the collector and the caller
     * run on different threads.
     */
    private class SessionScreen(
        private val observer: SessionObserver,
        scope: CoroutineScope,
    ) {
        private val lock = Any()
        private val model = TerminalScreenText()
        private val job: Job

        init {
            observer.sessionSize.value?.let { size ->
                synchronized(lock) { model.resize(size.columns, size.rows) }
            }
            synchronized(lock) { model.feed(observer.snapshot) }
            job = scope.launch {
                val sizeJob = launch {
                    observer.sessionSize.collect { size ->
                        if (size != null) synchronized(lock) { model.resize(size.columns, size.rows) }
                    }
                }
                try {
                    observer.output.collect { chunk -> synchronized(lock) { model.feed(chunk) } }
                } finally {
                    sizeJob.cancel()
                }
            }
        }

        fun screen(): String = synchronized(lock) { model.text() }

        /** Why the output stream ended; null while the observer is live. */
        val streamEnd: SessionObserverEnd? get() = observer.endReason.value

        /** One bounded write through the observer's ordered path, like the agent's. */
        suspend fun writeOrTimeout(bytes: ByteArray): Boolean =
            withTimeoutOrNull(WRITE_TIMEOUT_MS) { observer.write(bytes) } != null

        fun close() {
            job.cancel()
            observer.close()
        }
    }

    companion object {
        /** Long enough for in-flight output to land, short enough to stay interactive. */
        private const val SCREEN_SETTLE_MS = 250L

        /** The pause between typing a command and its Enter, for the echo to land. */
        private const val COMMAND_ECHO_MS = 80L

        /** How often the command wait re-reads the screen. */
        private const val OUTPUT_POLL_MS = 250L

        /** How often the command wait reports progress while it runs. */
        private const val PROGRESS_MS = 2_000L

        /** One write into the session; a channel this quiet is dead for interactive purposes. */
        private const val WRITE_TIMEOUT_MS = 10_000L

        /** How long to wait for the shell to show ^C and a fresh prompt after interrupting. */
        private const val INTERRUPT_SETTLE_MS = 400L

        private const val NANOS_PER_MS = 1_000_000L

        private val ENTER = byteArrayOf(0x0D)
        private val INTERRUPT = byteArrayOf(0x03)

        /** The process-wide implementation over the app's shared session hosts. */
        fun create(context: Context): AppMcpSessionOps {
            val app = context.applicationContext
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val localHost = RealSessions.host(app)
            val sshHost = SshSessions.host(app)
            return AppMcpSessionOps(
                backend = EnvironmentListing.backend(app),
                transportFor = { session, environment, spawn ->
                    if (spawn) {
                        val profile = RuntimeProfiles.store(app).profiles.value
                            .profileFor(environment)
                        (withContext(Dispatchers.IO) {
                            localHost.transport(session, environment, profile)
                        }) as? ObservableTransport
                    } else {
                        localHost.transport(session.id)
                    }
                },
                sshSessions = { sshHost.records.value },
                sshTransportFor = { id -> sshHost.transport(id) as? ObservableTransport },
                closeSshSession = { id -> sshHost.close(id) },
                scope = scope,
            )
        }
    }
}
