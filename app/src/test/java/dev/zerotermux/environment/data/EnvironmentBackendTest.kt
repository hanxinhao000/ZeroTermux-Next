package dev.zerotermux.environment.data

import dev.zerotermux.common.RepairMode
import dev.zerotermux.download.DownloadResult
import dev.zerotermux.download.NetworkState
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentFailure
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.RootfsInstall
import dev.zerotermux.environment.RootfsSource
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.runtime.data.TermuxBootstrap
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The mock backend's session and runtime-switch contract: setRuntime keeps an idle
 * environment's sessions and stops a running one first, toggling example data keeps the
 * real Termux sessions alive in both directions, and concurrent session creation never
 * loses records or duplicates ids.
 */
class EnvironmentBackendTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var filesDir: File
    private val network = MutableStateFlow(NetworkState(available = true, networkId = "wifi"))

    @Before
    fun setUp() {
        filesDir = temporaryFolder.newFolder("files")
    }

    private fun termuxInstaller(scope: CoroutineScope, installed: Boolean = false): TermuxInstaller {
        if (installed) {
            // The pre-record layout: the flag's environment kept its files at the files
            // root; the backend's one-time migration moves them under environments/<id>.
            File(filesDir, "usr").mkdirs()
            File(filesDir, "termux").mkdirs()
            File(filesDir, "termux/second-stage.done").writeText("v1")
        }
        return TermuxInstaller(
            filesDir = filesDir,
            scope = scope,
            release = {
                if (installed) {
                    TermuxBootstrap.Release(
                        version = "v1",
                        archive = TermuxBootstrap.Archive(
                            url = "https://x.example/a.zip",
                            sha256 = "0".repeat(64),
                        ),
                    )
                } else {
                    null
                }
            },
            bundledArchive = { _, _ -> false },
            secondStage = { true },
            dispatcher = Dispatchers.Unconfined,
        )
    }

    private val successfulFetch: suspend (RootfsSource, File, (Long, Long) -> Unit) -> DownloadResult =
        { _, target, onProgress ->
            target.parentFile?.mkdirs()
            target.writeText("archive")
            onProgress(target.length(), target.length())
            DownloadResult.Success(target, singleConnectionFallback = false)
        }

    private fun rootfsInstaller(
        scope: CoroutineScope,
        fetch: (suspend (RootfsSource, File, (Long, Long) -> Unit) -> DownloadResult)? = null,
    ) = RootfsInstaller(
        filesDir = filesDir,
        scope = scope,
        networkState = network,
        fetch = fetch ?: successfulFetch,
        unpack = { _, staging, _, _, _, onBytes ->
            staging.mkdirs()
            File(staging, "bin").mkdirs()
            File(staging, "bin/sh").writeText("#!/bin/sh\n")
            onBytes(12)
            RootfsUnpack.Result.Success(files = 1)
        },
        setup = { rootfs, _ ->
            File(rootfs, "etc").mkdirs()
            File(rootfs, "etc/resolv.conf").writeText("nameserver 8.8.8.8\n")
        },
        startService = {},
        dispatcher = Dispatchers.Unconfined,
    )

    private class RestartedInstall(
        val backend: MockEnvironmentBackend,
        val installer: RootfsInstaller,
        val fetches: AtomicInteger,
    )

    /**
     * A first backend whose install is parked inside [fetch] — the `.installing` marker it
     * leaves is what a killed process leaves behind.
     */
    private fun backendWithParkedInstall(
        prefs: FakePreferences,
        scope: CoroutineScope,
        fetch: suspend (RootfsSource, File, (Long, Long) -> Unit) -> DownloadResult,
    ): Pair<MockEnvironmentBackend, Long> {
        val first = MockEnvironmentBackend(
            preferences = prefs,
            termux = termuxInstaller(scope),
            rootfsInstaller = rootfsInstaller(scope, fetch),
            filesDir = filesDir,
            scope = scope,
        )
        val id = first.createEnvironment(
            Distribution.Debian, "boxed", RuntimeKind.PRoot, null, null, source(),
        )
        return first to id
    }

    /** The "restarted" backend over the same files and records [backendWithParkedInstall] used. */
    private fun restartedBackend(
        prefs: FakePreferences,
        fetch: (suspend (RootfsSource, File, (Long, Long) -> Unit) -> DownloadResult)? = null,
    ): RestartedInstall {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val fetches = AtomicInteger()
        val installer = rootfsInstaller(scope) { source, target, onProgress ->
            fetches.incrementAndGet()
            fetch?.invoke(source, target, onProgress) ?: successfulFetch(source, target, onProgress)
        }
        val backend = MockEnvironmentBackend(
            preferences = prefs,
            termux = termuxInstaller(scope),
            rootfsInstaller = installer,
            filesDir = filesDir,
            scope = scope,
        )
        return RestartedInstall(backend, installer, fetches)
    }

    private fun backend(
        prefs: FakePreferences = FakePreferences(emptyMap()),
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        termuxInstalled: Boolean = false,
        chrootCanLeave: StateFlow<Boolean> = MutableStateFlow(false),
    ): MockEnvironmentBackend = MockEnvironmentBackend(
        preferences = prefs,
        termux = termuxInstaller(scope, termuxInstalled),
        rootfsInstaller = rootfsInstaller(scope),
        filesDir = filesDir,
        scope = scope,
        chrootCanLeave = chrootCanLeave,
    )

    private fun source() = RootfsSource(
        itemId = "debian-trixie",
        url = "rootfs/debian-trixie-rootfs.tar.xz",
        sha256 = "a".repeat(64),
        size = 128,
        chunkSize = null,
        chunkSha256 = emptyList(),
        format = "rootfs-tar",
        compression = "xz",
        distribution = "debian",
        release = "trixie",
        installedSize = 64,
    )

    private fun env(backend: MockEnvironmentBackend, id: Long) =
        backend.snapshot.value.environments.single { it.id == id }

    @Test
    fun `setRuntime on an installed environment keeps its sessions`() {
        val backend = backend()
        val id = backend.createEnvironment(
            Distribution.Other, "boxed", RuntimeKind.PRoot, null, null, source(),
        )
        // The synchronous installer stubs leave the rootfs Installed, so the card reads Ready.
        assertEquals(EnvironmentStatus.Ready, env(backend, id).status)
        val session = backend.newSession(id)
        assertNotNull(session)

        backend.setRuntime(id, RuntimeKind.ChrootNg)

        val updated = env(backend, id)
        assertEquals(RuntimeKind.ChrootNg, updated.runtime)
        assertEquals(EnvironmentStatus.Ready, updated.status)
        assertEquals(listOf(session), backend.snapshot.value.terminals.map { it.id })
    }

    @Test
    fun `setRuntime on a running environment stops it first`() = runBlocking {
        val backend = backend()
        // No rootfs source: a plain environment that start() can move to Running.
        val id = backend.createEnvironment(Distribution.Debian, "plain", RuntimeKind.PRoot, null, null, null)
        backend.start(id)
        assertEquals(EnvironmentStatus.Running, env(backend, id).status)
        val session = backend.newSession(id)
        assertNotNull(session)

        backend.setRuntime(id, RuntimeKind.ChrootNg)

        val updated = env(backend, id)
        assertEquals(RuntimeKind.ChrootNg, updated.runtime)
        assertEquals(EnvironmentStatus.Stopped, updated.status)
        assertTrue(backend.snapshot.value.terminals.isEmpty())
    }

    @Test
    fun `enabling examples keeps real Termux sessions`() {
        val backend = backend(
            prefs = FakePreferences(mapOf("termux_enabled" to true)),
            termuxInstalled = true,
        )
        // The legacy flag migrates into an ordinary user record; its id is the next free one.
        val termux = backend.snapshot.value.environments.single {
            it.isUserCreated && it.runtime == RuntimeKind.Termux
        }
        assertEquals(EnvironmentStatus.Ready, termux.status)
        val termuxSession = backend.newSession(termux.id)
        assertNotNull(termuxSession)

        backend.resetExamples(true)

        assertTrue(
            "the Termux session must survive the examples switch",
            backend.snapshot.value.terminals.any { it.id == termuxSession },
        )
        // And switching back off keeps it too.
        backend.resetExamples(false)
        assertTrue(backend.snapshot.value.terminals.any { it.id == termuxSession })
    }

    @Test
    fun `concurrent session creation keeps every record with a unique id`() {
        val backend = backend(scope = CoroutineScope(SupervisorJob() + Dispatchers.Default))
        val id = backend.createEnvironment(
            Distribution.Other, "boxed", RuntimeKind.PRoot, null, null, source(),
        )
        // Re-create the installer on a real dispatcher is unnecessary: newSession is
        // synchronous, so the race is between caller threads directly.
        val threads = 8
        val perThread = 25
        val start = CountDownLatch(1)
        val ids = ConcurrentLinkedQueue<Long>()
        val workers = (1..threads).map {
            Thread {
                start.await()
                repeat(perThread) {
                    backend.newSession(id)?.let { ids.add(it) }
                }
            }
        }
        workers.forEach { it.start() }
        start.countDown()
        workers.forEach { it.join(10_000) }

        assertEquals(threads * perThread, ids.size)
        assertEquals(ids.size, ids.toSet().size)
        assertEquals(threads * perThread, backend.snapshot.value.terminalsOf(id).size)
    }

    @Test
    fun `user environment sessions survive both directions of the examples switch`() {
        val backend = backend()
        val id = backend.createEnvironment(
            Distribution.Other, "boxed", RuntimeKind.PRoot, null, null, source(),
        )
        val session = backend.newSession(id)
        assertNotNull(session)

        backend.resetExamples(true)
        assertTrue(backend.snapshot.value.terminals.any { it.id == session })
        backend.resetExamples(false)
        assertTrue(backend.snapshot.value.terminals.any { it.id == session })
    }

    @Test
    fun `setRuntime refuses while the environment is starting`() = runBlocking {
        val backend = backend()
        val id = backend.createEnvironment(Distribution.Debian, "plain", RuntimeKind.PRoot, null, null, null)
        val startJob = launch(Dispatchers.Default) { backend.start(id) }
        // Poll until the delayed start marks it Starting.
        val deadline = System.currentTimeMillis() + 5_000
        while (env(backend, id).status != EnvironmentStatus.Starting &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(10)
        }
        assertEquals(EnvironmentStatus.Starting, env(backend, id).status)

        backend.setRuntime(id, RuntimeKind.ChrootNg)

        assertEquals(RuntimeKind.PRoot, env(backend, id).runtime)
        startJob.join()
    }

    @Test
    fun `chroot cannot move to PRoot or chroot-ng while the switch is off`() {
        val backend = backend()
        val id = backend.createEnvironment(
            Distribution.Debian, "boxed", RuntimeKind.Chroot, null, null, source(),
        )

        assertFalse(backend.setRuntime(id, RuntimeKind.PRoot))
        assertFalse(backend.setRuntime(id, RuntimeKind.ChrootNg))
        assertEquals(RuntimeKind.Chroot, env(backend, id).runtime)
    }

    @Test
    fun `a refused chroot switch leaves a running environment alone`() = runBlocking {
        MockRuntimeProbe.rooted.value = true
        try {
            val backend = backend()
            // No rootfs source: a plain environment that start() can move to Running.
            val id = backend.createEnvironment(
                Distribution.Debian, "boxed", RuntimeKind.Chroot, null, null, null,
            )
            backend.start(id)
            assertEquals(EnvironmentStatus.Running, env(backend, id).status)
            val session = backend.newSession(id)
            assertNotNull(session)

            assertFalse(backend.setRuntime(id, RuntimeKind.PRoot))
            assertFalse(backend.setRuntime(id, RuntimeKind.ChrootNg))

            val unchanged = env(backend, id)
            assertEquals(RuntimeKind.Chroot, unchanged.runtime)
            assertEquals(EnvironmentStatus.Running, unchanged.status)
            assertEquals(listOf(session), backend.snapshot.value.terminals.map { it.id })
        } finally {
            MockRuntimeProbe.rooted.value = false
        }
    }

    @Test
    fun `the backend reads the switch's current value`() {
        val flag = MutableStateFlow(false)
        val backend = backend(chrootCanLeave = flag)
        val id = backend.createEnvironment(
            Distribution.Debian, "boxed", RuntimeKind.Chroot, null, null, source(),
        )

        assertFalse(backend.setRuntime(id, RuntimeKind.PRoot))
        flag.value = true
        assertTrue(backend.setRuntime(id, RuntimeKind.PRoot))
        assertEquals(RuntimeKind.PRoot, env(backend, id).runtime)
    }

    @Test
    fun `chroot moves to PRoot and chroot-ng while the switch is on`() = runBlocking {
        MockRuntimeProbe.rooted.value = true
        try {
            val backend = backend(chrootCanLeave = MutableStateFlow(true))
            // No rootfs source: a plain environment that start() can move to Running.
            val id = backend.createEnvironment(
                Distribution.Debian, "boxed", RuntimeKind.Chroot, null, null, null,
            )
            backend.start(id)
            assertEquals(EnvironmentStatus.Running, env(backend, id).status)

            assertTrue(backend.setRuntime(id, RuntimeKind.PRoot))
            assertEquals(RuntimeKind.PRoot, env(backend, id).runtime)
            assertEquals(EnvironmentStatus.Stopped, env(backend, id).status)
            // PRoot → chroot needs no switch, and chroot → chroot-ng is free again here.
            assertTrue(backend.setRuntime(id, RuntimeKind.Chroot))
            assertEquals(RuntimeKind.Chroot, env(backend, id).runtime)
            assertTrue(backend.setRuntime(id, RuntimeKind.ChrootNg))
            assertEquals(RuntimeKind.ChrootNg, env(backend, id).runtime)
        } finally {
            MockRuntimeProbe.rooted.value = false
        }
    }

    @Test
    fun `proot and chroot-ng swap freely and moving to chroot never needs the switch`() {
        val backend = backend()
        val proot = backend.createEnvironment(
            Distribution.Debian, "p", RuntimeKind.PRoot, null, null, source(),
        )
        val ng = backend.createEnvironment(
            Distribution.Debian, "n", RuntimeKind.ChrootNg, null, null, source(),
        )

        assertTrue(backend.setRuntime(proot, RuntimeKind.ChrootNg))
        assertTrue(backend.setRuntime(ng, RuntimeKind.PRoot))
        assertTrue(backend.setRuntime(proot, RuntimeKind.Chroot))
        assertTrue(backend.setRuntime(ng, RuntimeKind.Chroot))
        assertEquals(RuntimeKind.Chroot, env(backend, proot).runtime)
        assertEquals(RuntimeKind.Chroot, env(backend, ng).runtime)
    }

    @Test
    fun `example environment edits stay in memory`() {
        val prefs = FakePreferences(emptyMap())
        val backend = backend(prefs)
        backend.resetExamples(true)

        backend.rename(1, "renamed-example")
        backend.setProfile(1, RuntimeProfileStore.EXAMPLE_DEVELOPMENT)

        // The in-memory row reflects the edits...
        val example = env(backend, 1)
        assertEquals("renamed-example", example.customName)
        assertEquals(RuntimeProfileStore.EXAMPLE_DEVELOPMENT, example.profileId)
        // ...but nothing example-scoped is written to the shared preferences.
        assertNull(prefs.getString("example_name_1", null))
        assertNull(prefs.getString("example_profile_1", null))
        assertNull(prefs.getString("example_runtime_1", null))
    }

    @Test
    fun `start leaves an unfinished install alone and install resumes it`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var fetches = 0
        var failFetch = true
        val installer = RootfsInstaller(
            filesDir = filesDir,
            scope = scope,
            networkState = network,
            fetch = { _, target, onProgress ->
                fetches++
                if (failFetch) {
                    DownloadResult.IoError("down")
                } else {
                    target.parentFile?.mkdirs()
                    target.writeText("archive")
                    onProgress(target.length(), target.length())
                    DownloadResult.Success(target, singleConnectionFallback = false)
                }
            },
            unpack = { _, staging, _, _, _, onBytes ->
                staging.mkdirs()
                File(staging, "bin").mkdirs()
                File(staging, "bin/sh").writeText("#!/bin/sh\n")
                onBytes(12)
                RootfsUnpack.Result.Success(files = 1)
            },
            setup = { _, _ -> },
            startService = {},
            dispatcher = Dispatchers.Unconfined,
        )
        val backend = MockEnvironmentBackend(
            preferences = FakePreferences(emptyMap()),
            termux = termuxInstaller(scope),
            rootfsInstaller = installer,
            filesDir = filesDir,
            scope = scope,
        )
        val id = backend.createEnvironment(
            Distribution.Debian, "boxed", RuntimeKind.PRoot, null, null, source(),
        )
        // The install failed: the card reads Failed with the install reason, not "start".
        val failed = env(backend, id)
        assertEquals(EnvironmentStatus.Failed, failed.status)
        assertTrue(failed.failure is EnvironmentFailure.Install)
        assertEquals(1, fetches)

        // Start must not silently reinstall; install() is the only path that resumes it.
        backend.start(id)
        assertEquals(1, fetches)

        failFetch = false
        backend.install(id)
        val deadline = System.currentTimeMillis() + 10_000
        while (installer.stateOf(id) !is RootfsInstall.Installed &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(10)
        }
        assertEquals(RootfsInstall.Installed, installer.stateOf(id))
        assertTrue(fetches >= 2)
    }

    @Test
    fun `last used time survives a backend restart`() {
        val prefs = FakePreferences(emptyMap())
        val first = backend(prefs)
        val id = first.createEnvironment(
            Distribution.Debian, "boxed", RuntimeKind.PRoot, null, null, source(),
        )
        assertNotNull(first.newSession(id))
        val usedAt = env(first, id).lastUsedAt
        assertNotNull(usedAt)

        // A new backend over the same preferences and files simulates the process restarting.
        val second = backend(prefs)
        assertEquals(usedAt, env(second, id).lastUsedAt)
    }

    @Test
    fun `a runtime switch drops the example profile reference`() {
        val backend = backend()
        val id = backend.createEnvironment(
            Distribution.Other, "boxed", RuntimeKind.PRoot, null,
            RuntimeProfileStore.EXAMPLE_DEVELOPMENT, source(),
        )
        assertEquals(RuntimeProfileStore.EXAMPLE_DEVELOPMENT, env(backend, id).profileId)
        backend.setRuntime(id, RuntimeKind.ChrootNg)
        assertNull(env(backend, id).profileId)
    }

    @Test
    fun `resumeInstalls continues an install killed mid-download`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val prefs = FakePreferences(emptyMap())
        val (_, id) = backendWithParkedInstall(prefs, scope) { _, _, _ -> awaitCancellation() }
        assertTrue(File(filesDir, "environments/$id/.installing").isFile)

        // The restarted backend reads the leftover marker as interrupted — stopped,
        // not failed — and resumeInstalls() runs the same install() a retry would.
        val restarted = restartedBackend(prefs)
        val interrupted = RootfsInstall.Interrupted(RootfsInstall.Phase.Download)
        assertEquals(interrupted, restarted.installer.stateOf(id))
        assertEquals(interrupted, env(restarted.backend, id).install)
        assertEquals(EnvironmentStatus.Stopped, env(restarted.backend, id).status)

        restarted.backend.resumeInstalls()

        val deadline = System.currentTimeMillis() + 10_000
        while (restarted.installer.stateOf(id) !is RootfsInstall.Installed &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(10)
        }
        assertEquals(RootfsInstall.Installed, restarted.installer.stateOf(id))
        assertEquals(1, restarted.fetches.get())
        assertEquals(EnvironmentStatus.Ready, env(restarted.backend, id).status)
    }

    @Test
    fun `resumeInstalls leaves an interrupted install alone in repair mode`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val prefs = FakePreferences(emptyMap())
        val (_, id) = backendWithParkedInstall(prefs, scope) { _, _, _ -> awaitCancellation() }

        val restarted = restartedBackend(prefs)
        RepairMode.requested = true
        try {
            restarted.backend.resumeInstalls()
        } finally {
            RepairMode.requested = false
        }

        assertEquals(0, restarted.fetches.get())
        assertEquals(
            RootfsInstall.Interrupted(RootfsInstall.Phase.Download),
            restarted.installer.stateOf(id),
        )
        assertEquals(EnvironmentStatus.Stopped, env(restarted.backend, id).status)
    }

    @Test
    fun `resumeInstalls leaves a recorded failure for the user`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val prefs = FakePreferences(emptyMap())
        val (_, id) = backendWithParkedInstall(prefs, scope) { _, _, _ ->
            DownloadResult.IoError("down")
        }

        val restarted = restartedBackend(prefs)
        restarted.backend.resumeInstalls()

        assertEquals(0, restarted.fetches.get())
        assertTrue(restarted.installer.stateOf(id) is RootfsInstall.Failed)
        assertEquals(EnvironmentStatus.Failed, env(restarted.backend, id).status)
    }

    // -- Termux environments ---------------------------------------------------

    @Test
    fun `every addTermuxEnvironment call creates a new numbered environment`() {
        val backend = backend()
        val first = backend.addTermuxEnvironment()
        val second = backend.addTermuxEnvironment()

        assertTrue(first != second)
        val termuxEnvs = backend.snapshot.value.environments.filter {
            it.isUserCreated && it.runtime == RuntimeKind.Termux
        }
        assertEquals(2, termuxEnvs.size)
        // The first keeps the distribution's name; the duplicate is numbered like the
        // creation screen's own rule.
        assertEquals("Termux", env(backend, first).customName)
        assertEquals("Termux (2)", env(backend, second).customName)
    }

    @Test
    fun `deleting one Termux environment removes only its files and record`() = runBlocking {
        val backend = backend()
        val first = backend.addTermuxEnvironment()
        val second = backend.addTermuxEnvironment()
        // Stand-in files so the delete has something real to remove.
        File(filesDir, "environments/$first/usr/bin").mkdirs()
        File(filesDir, "environments/$first/usr/bin/tool").writeText("x")
        File(filesDir, "environments/$second/usr/bin").mkdirs()
        File(filesDir, "environments/$second/usr/bin/tool").writeText("y")

        assertTrue(backend.delete(first))

        assertFalse(File(filesDir, "environments/$first").exists())
        assertTrue(File(filesDir, "environments/$second/usr/bin/tool").isFile)
        val remaining = backend.snapshot.value.environments.filter {
            it.isUserCreated && it.runtime == RuntimeKind.Termux
        }
        assertEquals(listOf(second), remaining.map { it.id })
    }

    @Test
    fun `a deleted Termux environment can be added again as a fresh one`() = runBlocking {
        val backend = backend()
        val first = backend.addTermuxEnvironment()
        File(filesDir, "environments/$first/usr").mkdirs()
        assertTrue(backend.delete(first))

        val second = backend.addTermuxEnvironment()

        assertTrue(second != first)
        // The fresh environment owns an empty directory of its own; nothing of the
        // deleted one's files came back.
        assertFalse(File(filesDir, "environments/$second/usr").exists())
        assertEquals(1, backend.snapshot.value.environments.count {
            it.isUserCreated && it.runtime == RuntimeKind.Termux
        })
    }

    @Test
    fun `a Termux environment renames like any other`() {
        val prefs = FakePreferences(emptyMap())
        val backend = backend(prefs)
        val id = backend.addTermuxEnvironment()

        backend.rename(id, "build box")

        assertEquals("build box", env(backend, id).customName)
        // The name is part of the persisted record, not a session-only edit.
        assertTrue(prefs.getString("environments", "").orEmpty().contains("build box"))
    }

    @Test
    fun `a Termux environment that never installed reads Idle`() {
        val backend = backend()
        // createEnvironment does not install; only addTermuxEnvironment does.
        val id = backend.createEnvironment(
            Distribution.Termux, "idle", RuntimeKind.Termux, null, null, null,
        )

        val environment = env(backend, id)
        assertEquals(RootfsInstall.Idle, environment.install)
        assertEquals(EnvironmentStatus.Stopped, environment.status)
    }

    @Test
    fun `a failed Termux install reports Failed with the unpack phase`() {
        // The stub installer has no release, so the install fails before unpacking.
        val backend = backend()
        val id = backend.addTermuxEnvironment()

        val environment = env(backend, id)
        assertEquals(
            RootfsInstall.Failed(EnvironmentFailure.Install.Files, RootfsInstall.Phase.Unpack),
            environment.install,
        )
        assertEquals(EnvironmentStatus.Failed, environment.status)
        assertEquals(EnvironmentFailure.Install.Files, environment.failure)
    }

    @Test
    fun `a failed Termux install keeps its phase across a restart`() {
        val prefs = FakePreferences(emptyMap())
        val first = backend(prefs)
        val id = first.addTermuxEnvironment()

        // A new backend over the same files and records is the restarted process: the
        // marker's phase survives, so the card still reads the failed unpack step.
        val second = backend(prefs)
        val environment = env(second, id)
        assertEquals(
            RootfsInstall.Failed(EnvironmentFailure.Install.Files, RootfsInstall.Phase.Unpack),
            environment.install,
        )
        assertEquals(EnvironmentStatus.Failed, environment.status)
    }

    @Test
    fun `a Termux install killed mid-run reads as interrupted install`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val prefs = FakePreferences(emptyMap())
        // The archive copy parks forever — the killed-process stand-in — after the
        // in-progress marker already named the unpack step.
        val parked = TermuxInstaller(
            filesDir = filesDir,
            scope = scope,
            release = {
                TermuxBootstrap.Release(
                    version = "v1",
                    archive = TermuxBootstrap.Archive(
                        url = "https://x.example/a.zip",
                        sha256 = "0".repeat(64),
                    ),
                )
            },
            bundledArchive = { _, _ -> awaitCancellation() },
            secondStage = { true },
            dispatcher = Dispatchers.Unconfined,
        )
        val first = MockEnvironmentBackend(
            preferences = prefs,
            termux = parked,
            rootfsInstaller = rootfsInstaller(scope),
            filesDir = filesDir,
            scope = scope,
        )
        val id = first.addTermuxEnvironment()
        assertTrue(File(filesDir, "environments/$id/termux/.installing").isFile)
        assertEquals(
            RootfsInstall.Installing(RootfsInstall.Phase.Unpack),
            env(first, id).install,
        )

        // The restarted backend reads the leftover marker as interrupted, not failed.
        val restarted = backend(prefs)
        val environment = env(restarted, id)
        assertEquals(
            RootfsInstall.Interrupted(RootfsInstall.Phase.Unpack),
            environment.install,
        )
        assertEquals(EnvironmentStatus.Stopped, environment.status)
    }

    @Test
    fun `an installed Termux environment reports Installed`() {
        val backend = backend(
            prefs = FakePreferences(mapOf("termux_enabled" to true)),
            termuxInstalled = true,
        )
        val termux = backend.snapshot.value.environments.single {
            it.isUserCreated && it.runtime == RuntimeKind.Termux
        }

        assertEquals(RootfsInstall.Installed, termux.install)
        assertEquals(EnvironmentStatus.Ready, termux.status)
    }
}
