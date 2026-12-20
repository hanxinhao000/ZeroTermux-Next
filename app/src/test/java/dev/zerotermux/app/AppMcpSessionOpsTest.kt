package dev.zerotermux.app

import dev.zerotermux.plugins.region.RegionCallOrigin
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentSnapshot
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.PluginRuntimeRef
import dev.zerotermux.environment.RootfsInstall
import dev.zerotermux.environment.RootfsSource
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.environment.data.EnvironmentBackend
import dev.zerotermux.mcp.McpCommandSource
import dev.zerotermux.mcp.McpFailReason
import dev.zerotermux.mcp.McpKeyStroke
import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpSessionKind
import dev.zerotermux.mcp.McpSpecialKey
import dev.zerotermux.mcp.McpToolError
import dev.zerotermux.plugins.PluginServices
import dev.zerotermux.ssh.SshConnection
import dev.zerotermux.ssh.SshPreviewSession
import dev.zerotermux.terminal.ObservableTransport
import dev.zerotermux.terminal.SessionFanout
import dev.zerotermux.terminal.SessionObserver
import dev.zerotermux.terminal.TerminalSize
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The app-side MCP session operations: list merges backend and SSH records, screen reads the transport's observer, writes and commands go through the same fan-out. */
class AppMcpSessionOpsTest {

    private val environment = LinuxEnvironment(
        id = 7,
        distribution = Distribution.Debian,
        runtime = RuntimeKind.ChrootNg,
        storageBytes = 1_200_000_000L,
        status = EnvironmentStatus.Running,
        customName = "work",
        startedAt = 111L,
        lastUsedAt = 222L,
        declaredRuntimes = setOf(RuntimeKind.Chroot, RuntimeKind.PRoot),
        profileId = "dev",
        rootfs = null,
        install = RootfsInstall.Installed,
        failure = null,
    )

    private val backend = FakeBackend(
        EnvironmentSnapshot(
            environments = listOf(environment),
            terminals = listOf(
                TerminalSession(
                    id = 42,
                    environmentId = 7,
                    number = 1,
                    directory = "/root",
                    lastCommand = "ls",
                    lastActiveAt = 333L,
                    runningProgram = "htop",
                    title = "build",
                ),
                TerminalSession(
                    id = 43,
                    environmentId = 7,
                    number = 2,
                    directory = "~",
                    lastCommand = null,
                    lastActiveAt = 334L,
                ),
            ),
        ),
    )

    private val transports = mutableMapOf<Long, FakeTransport>()
    private val sshTransports = mutableMapOf<String, FakeTransport>()
    private var sshRecords = listOf<SshPreviewSession>()
    private val closedSsh = mutableListOf<String>()

    private val ops = AppMcpSessionOps(
        backend = backend,
        transportFor = { session, _, _ -> transports[session.id] },
        sshSessions = { sshRecords },
        sshTransportFor = { id -> sshTransports[id] },
        closeSshSession = { id -> closedSsh += id },
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        screenSettleMs = 0,
        endMarkerFactory = { "TESTMARK" },
    )

    @Test
    fun listMapsLocalAndSshSessions() = runBlocking {
        sshRecords = listOf(
            SshPreviewSession(
                id = "ssh-1",
                hostId = "host-1",
                number = 3,
                openedAt = 555L,
                connection = SshConnection.Connected,
            ),
        )
        val sessions = (ops.list() as McpOpResult.Ok).value
        assertEquals(3, sessions.size)

        val local = sessions.filter { it.kind == McpSessionKind.Environment }
        assertEquals(listOf("42", "43"), local.map { it.id })
        val first = local.first()
        assertEquals(7L, first.environmentId)
        assertNull(first.sshHostId)
        assertEquals(1, first.number)
        assertEquals("/root", first.directory)
        assertEquals("build", first.title)
        assertEquals("ls", first.lastCommand)
        assertEquals("htop", first.runningProgram)
        assertNull(first.connection)
        assertNull(first.openedAt)
        assertEquals(333L, first.lastActiveAt)

        val ssh = sessions.single { it.kind == McpSessionKind.Ssh }
        assertEquals("ssh-1", ssh.id)
        assertEquals("host-1", ssh.sshHostId)
        assertNull(ssh.environmentId)
        assertEquals(3, ssh.number)
        assertEquals("connected", ssh.connection)
        assertEquals(555L, ssh.openedAt)
        assertNull(ssh.directory)
        assertNull(ssh.lastActiveAt)
    }

    @Test
    fun screenReturnsTheSessionScreenText() = runBlocking {
        val transport = FakeTransport()
        transports[42] = transport
        transport.emit("zt$ ls\r\nfile1  file2\r\n".toByteArray())

        val result = ops.screen("42")
        val text = (result as McpOpResult.Ok).value
        assertTrue(text.contains("zt$ ls"))
        assertTrue(text.contains("file1  file2"))
    }

    @Test
    fun screenReadsAnSshSessionThroughItsTransport() = runBlocking {
        val transport = FakeTransport()
        sshTransports["ssh-1"] = transport
        sshRecords = listOf(
            SshPreviewSession("ssh-1", "host-1", 1, openedAt = 555L, connection = SshConnection.Connected),
        )
        transport.emit("remote$ whoami\r\nroot\r\n".toByteArray())

        val result = ops.screen("ssh-1")
        val text = (result as McpOpResult.Ok).value
        assertTrue(text.contains("root"))
    }

    @Test
    fun screenStillAnswersForAnEndedSession() = runBlocking {
        val transport = FakeTransport()
        transports[42] = transport
        transport.emit("last words\r\n".toByteArray())
        transport.end()

        val result = ops.screen("42")
        val text = (result as McpOpResult.Ok).value
        assertTrue(text.contains("last words"))
    }

    @Test
    fun screenUnknownSessionIsNotFound() = runBlocking {
        val result = ops.screen("99")
        assertEquals(McpToolError.NotFound("session 99"), (result as McpOpResult.Failed).error)
    }

    @Test
    fun screenSessionWithoutProcessIsUnavailable() = runBlocking {
        val result = ops.screen("43")
        val error = (result as McpOpResult.Failed).error as McpToolError.Failed
        assertEquals(McpFailReason.Unavailable, error.reason)
    }

    @Test
    fun openCreatesASessionThroughTheBackend() = runBlocking {
        val result = ops.open(7, "task")
        val session = (result as McpOpResult.Ok).value
        assertEquals("44", session.id)
        assertEquals(McpSessionKind.Environment, session.kind)
        assertEquals(7L, session.environmentId)
        assertEquals("task", session.title)
        assertEquals(listOf("newSession:7:task"), backend.calls)
    }

    @Test
    fun openUnknownEnvironmentIsNotFound() = runBlocking {
        val result = ops.open(99, null)
        assertEquals(McpToolError.NotFound("environment 99"), (result as McpOpResult.Failed).error)
        assertEquals(emptyList<String>(), backend.calls)
    }

    @Test
    fun openWhenTheBackendRefusesIsUnavailable() = runBlocking {
        backend.refuseSession = true
        val result = ops.open(7, null)
        val error = (result as McpOpResult.Failed).error as McpToolError.Failed
        assertEquals(McpFailReason.Unavailable, error.reason)
    }

    @Test
    fun closeEndsLocalAndSshSessions() = runBlocking {
        sshRecords = listOf(
            SshPreviewSession("ssh-1", "host-1", 1, openedAt = 555L, connection = SshConnection.Connected),
        )
        assertTrue(ops.close("42") is McpOpResult.Ok)
        assertTrue(ops.close("ssh-1") is McpOpResult.Ok)
        assertEquals(listOf("closeSession:42"), backend.calls)
        assertEquals(listOf("ssh-1"), closedSsh)
    }

    @Test
    fun closeUnknownSessionIsNotFound() = runBlocking {
        val result = ops.close("99")
        assertEquals(McpToolError.NotFound("session 99"), (result as McpOpResult.Failed).error)
    }

    @Test
    fun sendKeysWritesTheStrokeBytes() = runBlocking {
        val transport = FakeTransport()
        transports[42] = transport
        val result = ops.sendKeys(
            "42",
            listOf(
                McpKeyStroke.Text("ls"),
                McpKeyStroke.Key(McpSpecialKey.Enter),
                McpKeyStroke.Key(McpSpecialKey.Up),
                McpKeyStroke.Key(McpSpecialKey.CtrlC),
            ),
        )
        assertTrue(result is McpOpResult.Ok)
        val expected = "ls".toByteArray() + byteArrayOf(0x0D) +
            "\u001B[A".toByteArray() + byteArrayOf(0x03)
        assertEquals(1, transport.written.size)
        assertTrue(transport.written.single().contentEquals(expected))
    }

    @Test
    fun sendKeysToAnEndedSessionIsUnavailable() = runBlocking {
        val transport = FakeTransport()
        transports[42] = transport
        transport.exitStatus.value = 0
        val result = ops.sendKeys("42", listOf(McpKeyStroke.Text("x")))
        val error = (result as McpOpResult.Failed).error as McpToolError.Failed
        assertEquals(McpFailReason.Unavailable, error.reason)
        assertTrue(transport.written.isEmpty())
    }

    @Test
    fun sendKeysToADisconnectedSshSessionIsUnavailable() = runBlocking {
        sshRecords = listOf(
            SshPreviewSession("ssh-1", "host-1", 1, openedAt = 555L, connection = SshConnection.Disconnected),
        )
        sshTransports["ssh-1"] = FakeTransport()
        val result = ops.sendKeys("ssh-1", listOf(McpKeyStroke.Text("x")))
        val error = (result as McpOpResult.Failed).error as McpToolError.Failed
        assertEquals(McpFailReason.Unavailable, error.reason)
    }

    @Test
    fun runCommandReturnsTheExitCodeAndOutput() = runBlocking {
        val transport = FakeTransport()
        transports[42] = transport
        var enters = 0
        transport.onWrite = { bytes ->
            if (bytes.contentEquals(byteArrayOf(0x0D))) {
                enters++
                transport.emit("\r\n".toByteArray())
                if (enters == 2) transport.emit("out1\r\nTESTMARK0\r\n".toByteArray())
            } else {
                transport.emit(bytes)
            }
        }

        val result = ops.runCommand(
            "42",
            "ls",
            10_000,
            McpCommandSource(serviceId = "svc", serviceName = "Service"),
            progress = null,
        )
        val command = (result as McpOpResult.Ok).value
        assertEquals(0, command.exitCode)
        assertFalse(command.timedOut)
        assertTrue(command.output.contains("out1"))
    }

    @Test
    fun runCommandTimesOutAndInterrupts() = runBlocking {
        val transport = FakeTransport()
        transports[42] = transport
        val result = ops.runCommand(
            "42",
            "sleep 60",
            300,
            McpCommandSource(serviceId = "svc", serviceName = "Service"),
            progress = null,
        )
        val command = (result as McpOpResult.Ok).value
        assertNull(command.exitCode)
        assertTrue(command.timedOut)
        assertTrue(transport.written.any { it.contentEquals(byteArrayOf(0x03)) })
    }

    @Test
    fun runCommandOnAnEndedSessionIsUnavailable() = runBlocking {
        val transport = FakeTransport()
        transports[42] = transport
        transport.exitStatus.value = 0
        val result = ops.runCommand(
            "42",
            "ls",
            1_000,
            McpCommandSource(serviceId = "svc", serviceName = "Service"),
            progress = null,
        )
        val error = (result as McpOpResult.Failed).error as McpToolError.Failed
        assertEquals(McpFailReason.Unavailable, error.reason)
        assertTrue(transport.written.isEmpty())
    }

    /** An [ObservableTransport] over a real [SessionFanout], so observers behave exactly like on a pty. */
    private class FakeTransport : ObservableTransport {
        private val fanout = SessionFanout(this)
        val written = mutableListOf<ByteArray>()
        var onWrite: ((ByteArray) -> Unit)? = null
        override val output: Flow<ByteArray> = emptyFlow()
        override val exitStatus = MutableStateFlow<Int?>(null)
        override suspend fun write(bytes: ByteArray) {
            written += bytes
            onWrite?.invoke(bytes)
        }
        override fun resize(size: TerminalSize) = Unit
        override fun close() = Unit
        override fun attachObserver(): SessionObserver = fanout.attach()
        override val observers: List<SessionObserver> get() = fanout.observers
        override var orderedWriter: (suspend (ByteArray) -> Unit)? = null
        fun emit(bytes: ByteArray) = fanout.publish(bytes)
        fun end() = fanout.end()
    }

    private class FakeBackend(
        initial: EnvironmentSnapshot,
    ) : EnvironmentBackend {
        val calls = mutableListOf<String>()
        private val state = MutableStateFlow(initial)
        override val snapshot: StateFlow<EnvironmentSnapshot> = state
        var refuseSession = false
        override val pluginServices: PluginServices? get() = null
        override suspend fun start(id: Long) {
            calls += "start:$id"
        }
        override fun stop(id: Long) {
            calls += "stop:$id"
        }
        override fun repair(id: Long) {
            calls += "repair:$id"
        }
        override fun openSession(id: Long): Long? = null
        override fun newSession(id: Long, title: String?, origin: RegionCallOrigin, fromSession: Long?): Long? {
            if (refuseSession) return null
            calls += "newSession:$id:${title.orEmpty()}"
            val session = TerminalSession(
                id = 44,
                environmentId = id,
                number = 9,
                directory = "~",
                lastCommand = null,
                lastActiveAt = 0L,
                title = title,
            )
            state.value = state.value.copy(terminals = state.value.terminals + session)
            return 44
        }
        override fun closeSession(sessionId: Long) {
            calls += "closeSession:$sessionId"
        }
        override fun touchSession(sessionId: Long) = Unit
        override suspend fun sessionRunningProgram(sessionId: Long): String? = null
        override fun createEnvironment(
            distribution: Distribution,
            name: String,
            runtime: RuntimeKind,
            declaredRuntimes: Set<RuntimeKind>?,
            profileId: String?,
            rootfs: RootfsSource?,
            pluginRuntime: PluginRuntimeRef?,
        ): Long = 0
        override fun addTermuxEnvironment(): Long = 0
        override fun cloneEnvironment(source: LinuxEnvironment, name: String): Long? = null
        override fun rename(id: Long, name: String) = Unit
        override fun clearName(id: Long) = Unit
        override fun setRuntime(id: Long, runtime: RuntimeKind): Boolean = false
        override fun setProfile(id: Long, profileId: String?) = Unit
        override fun forgetProfile(profileId: String) = Unit
        override suspend fun delete(id: Long): Boolean = true
        override suspend fun deleteAll(ids: Set<Long>): Boolean = true
        override suspend fun cancelInstall(id: Long) = Unit
        override fun install(id: Long) = Unit
        override fun resumeInstalls() = Unit
        override suspend fun availableShells(id: Long): List<String>? = null
        override suspend fun loginShell(id: Long): String? = null
        override suspend fun setLoginShell(id: Long, shell: String): Boolean = false
    }
}
