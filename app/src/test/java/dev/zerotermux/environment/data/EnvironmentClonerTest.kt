package dev.zerotermux.environment.data

import dev.zerotermux.runtime.TEST_TERMUX_APP
import dev.zerotermux.plugins.region.RegionCallOrigin
import dev.zerotermux.environment.CloneJob
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentClone
import dev.zerotermux.environment.EnvironmentSnapshot
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.OsReleaseInfo
import dev.zerotermux.environment.PluginRuntimeRef
import dev.zerotermux.environment.RootfsSource
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.plugins.PluginServices
import dev.zerotermux.runtime.ElfArchitecture
import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.runtime.RuntimePaths
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The clone pipeline end to end: a real [EnvironmentExporter] with a fake packer process
 * streams a plain tar through the real zstd compressor into the real [RootfsUnpack], so
 * the tests see exactly what a device sees — minus the guest engines.
 */
class EnvironmentClonerTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var filesDir: File
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        filesDir = temporaryFolder.newFolder("files")
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    // ---- fakes -----------------------------------------------------------------

    /** The backend surface a clone touches: records plus delete; everything else is inert. */
    private class FakeBackend(
        environments: List<LinuxEnvironment>,
    ) : EnvironmentBackend {
        private val _snapshot = MutableStateFlow(
            EnvironmentSnapshot(environments, emptyList()),
        )
        override val snapshot: StateFlow<EnvironmentSnapshot> = _snapshot
        override val pluginServices: PluginServices? = null
        private var nextId = 100L

        override fun cloneEnvironment(source: LinuxEnvironment, name: String): Long? {
            if (_snapshot.value.environments.none { it.id == source.id }) return null
            val clone = newEnvironmentRecord(nextId++, source.distribution).copy(
                customName = normalizedName(name),
                runtime = source.runtime,
                declaredRuntimes = source.declaredRuntimes,
                profileId = source.profileId,
                rootfs = source.rootfs,
                pluginRuntime = source.pluginRuntime,
                osRelease = source.osRelease,
            )
            _snapshot.value = _snapshot.value.copy(
                environments = _snapshot.value.environments + clone,
            )
            return clone.id
        }

        override suspend fun delete(id: Long): Boolean {
            _snapshot.value = _snapshot.value.copy(
                environments = _snapshot.value.environments.filterNot { it.id == id },
            )
            return true
        }

        override suspend fun deleteAll(ids: Set<Long>): Boolean {
            _snapshot.value = _snapshot.value.copy(
                environments = _snapshot.value.environments.filterNot { it.id in ids },
            )
            return true
        }

        override suspend fun start(id: Long) = Unit
        override fun stop(id: Long) = Unit
        override fun repair(id: Long) = Unit
        override fun openSession(id: Long): Long? = null
        override fun newSession(id: Long, title: String?, origin: RegionCallOrigin, fromSession: Long?): Long? = null
        override fun closeSession(sessionId: Long) = Unit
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
        ): Long = error("unused")
        override fun addTermuxEnvironment(): Long = error("unused")
        override fun rename(id: Long, name: String) = Unit
        override fun clearName(id: Long) = Unit
        override fun setRuntime(id: Long, runtime: RuntimeKind): Boolean = false
        override fun setProfile(id: Long, profileId: String?) = Unit
        override fun forgetProfile(profileId: String) = Unit
        override suspend fun cancelInstall(id: Long) = Unit
        override fun install(id: Long) = Unit
        override fun resumeInstalls() = Unit
        override suspend fun availableShells(id: Long): List<String>? = null
        override suspend fun loginShell(id: Long): String? = null
        override suspend fun setLoginShell(id: Long, shell: String): Boolean = false
    }

    private class FakeSessions : ImportSessionGuard {
        val live = mutableSetOf<Long>()
        override fun blockEnvironments(ids: Set<Long>) = Unit
        override fun unblockEnvironments(ids: Set<Long>) = Unit
        override fun liveEnvironmentIds(): Set<Long> = live.toSet()
    }

    /** An input stream that serves [payload] then either ends or blocks until closed. */
    private class FakeInput(
        private val payload: ByteArray,
        private val block: Boolean,
        private val trickleMs: Long = 0,
    ) : InputStream() {
        private var pos = 0
        @Volatile var closed = false

        override fun read(): Int {
            val one = ByteArray(1)
            val n = read(one, 0, 1)
            return if (n < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            while (!closed && pos >= payload.size && block) Thread.sleep(5)
            if (closed || pos >= payload.size) return -1
            if (trickleMs > 0) Thread.sleep(trickleMs)
            val n = minOf(len, payload.size - pos)
            System.arraycopy(payload, pos, b, off, n)
            pos += n
            return n
        }

        override fun close() {
            closed = true
        }
    }

    /** A process whose stdout is [payload]; [eof] decides whether it then ends or stalls. */
    private class FakeProcess(
        payload: ByteArray,
        eof: Boolean,
        private val exitCode: Int = 0,
        trickleMs: Long = 0,
    ) : Process() {
        private val input = FakeInput(payload, block = !eof, trickleMs = trickleMs)
        private val stdin = ByteArrayOutputStream()
        private val stderr = ByteArrayInputStream(ByteArray(0))
        private val done = CountDownLatch(1)
        @Volatile var destroyed = false

        init {
            if (eof) done.countDown()
        }

        override fun getInputStream() = input
        override fun getOutputStream() = stdin
        override fun getErrorStream() = stderr
        override fun waitFor(): Int {
            done.await(30, TimeUnit.SECONDS)
            return if (destroyed) 143 else exitCode
        }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            done.await(timeout, unit)
            return true
        }
        override fun exitValue(): Int = if (destroyed) 143 else exitCode
        override fun destroy() {
            destroyed = true
            input.close()
            done.countDown()
        }
        override fun destroyForcibly(): Process = also { destroy() }
    }

    private fun tarBytes(entries: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        TarArchiveOutputStream(out).use { tar ->
            entries.forEach { (name, content) ->
                val entry = TarArchiveEntry(name).apply { size = content.size.toLong() }
                tar.putArchiveEntry(entry)
                tar.write(content)
                tar.closeArchiveEntry()
            }
        }
        return out.toByteArray()
    }

    // ---- fixtures ----------------------------------------------------------------

    private fun paths() = RuntimePaths(
        nativeLibraryDir = "/nonexistent",
        filesDir = filesDir.path,
        prootTempDir = File(filesDir, "tmp").path,
        chrootNgTempDir = File(filesDir, "cng-tmp").path,
        suPath = null,
        environment = mapOf("PATH" to "/system/bin:/system/xbin"),
        termuxApp = TEST_TERMUX_APP,
    )

    private fun prootEnv(id: Long = 10L) = LinuxEnvironment(
        id = id,
        distribution = Distribution.Alpine,
        runtime = RuntimeKind.PRoot,
        storageBytes = null,
        status = EnvironmentStatus.Stopped,
    )

    private fun termuxEnvRecord(id: Long = 11L) = LinuxEnvironment(
        id = id,
        distribution = Distribution.Termux,
        runtime = RuntimeKind.Termux,
        storageBytes = null,
        status = EnvironmentStatus.Stopped,
        osRelease = OsReleaseInfo.TERMUX,
    )

    /** The on-disk shape a usable PRoot environment has: rootfs with tar plus content. */
    private fun prootFiles(id: Long = 10L) {
        val rootfs = File(filesDir, "environments/$id/rootfs")
        File(rootfs, "bin").mkdirs()
        File(rootfs, "bin/tar").writeText("#!/bin/sh\n")
        File(rootfs, "etc").mkdirs()
        File(rootfs, "etc/os-release").writeText("ID=alpine\n")
    }

    /** The on-disk shape a usable Termux environment has: prefix with tar plus a home. */
    private fun termuxFiles(id: Long = 11L) {
        val envDir = File(filesDir, "environments/$id")
        File(envDir, "files/usr/bin").mkdirs()
        File(envDir, "files/usr/bin/tar").writeText("#!/bin/sh\n")
        File(envDir, "files/home").mkdirs()
    }

    private fun termuxInstaller() = TermuxInstaller(
        filesDir = filesDir,
        scope = scope,
        release = { null },
        bootstrapPackages = { null },
        // Cloning copies an installed environment; a test that reaches a download is wrong.
        fetch = { _, _, _ -> error("clone tests never download a bootstrap") },
        networkState = null,
        secondStage = { false },
    )

    private fun cloner(
        backend: FakeBackend,
        sessions: FakeSessions = FakeSessions(),
        launch: (LaunchSpec) -> Process,
        onPluginScope: (Long, Long) -> Unit = { _, _ -> },
        setupRootfs: (File, LinuxEnvironment) -> Unit = { rootfs, _ ->
            File(rootfs, "etc").mkdirs()
            File(rootfs, "etc/resolv.conf").writeText("nameserver 1.1.1.1\n")
            File(rootfs, "etc/hosts").writeText("127.0.0.1 localhost\n")
        },
        freeSpace: () -> Long = { filesDir.usableSpace },
    ): EnvironmentCloner {
        val exporter = EnvironmentExporter(
            filesDir = filesDir,
            paths = paths(),
            scope = scope,
            appVersion = "test",
            deviceArch = ElfArchitecture.Arm64,
            chrootNgPackable = { false },
            suPathResolver = { null },
            startService = {},
            readMounts = { "" },
            launch = launch,
            dispatcher = Dispatchers.IO,
        )
        return EnvironmentCloner(
            filesDir = filesDir,
            backend = backend,
            exporter = exporter,
            termux = termuxInstaller(),
            scope = scope,
            sessions = sessions,
            startService = {},
            displayNameOf = { it.customName ?: it.distribution.name },
            copyPluginScope = onPluginScope,
            setupRootfs = setupRootfs,
            freeSpace = freeSpace,
            measureBytes = { directorySizeBytes(it, emptySet(), ::jvmFileStat) },
            dispatcher = Dispatchers.IO,
        )
    }

    private fun distroPayload(): ByteArray = tarBytes(
        listOf(
            "zerotermux-next.json" to """{"format":"zerotermux-rootfs","name":"Alpine"}""".toByteArray(),
            "rootfs/bin/sh" to "#!/bin/sh\necho cloned\n".toByteArray(),
            "rootfs/etc/os-release" to "ID=alpine\nVERSION_ID=3.25\n".toByteArray(),
            "rootfs/home/user/note.txt" to "clone me\n".toByteArray(),
        ),
    )

    /**
     * A payload past the packer's first zstd flush window: below it the compressor holds
     * every byte until close, so a never-ending packer would starve the pipe and the
     * clone would never report progress — the mid-stream state the cancel test needs.
     */
    private fun distroPayloadStreaming(): ByteArray = tarBytes(
        listOf(
            "zerotermux-next.json" to """{"format":"zerotermux-rootfs","name":"Alpine"}""".toByteArray(),
            "rootfs/bin/sh" to "#!/bin/sh\necho cloned\n".toByteArray(),
            "rootfs/etc/os-release" to "ID=alpine\nVERSION_ID=3.25\n".toByteArray(),
            "rootfs/big.bin" to ByteArray(5 * 1024 * 1024),
        ),
    )

    private fun termuxPayload(): ByteArray = tarBytes(
        listOf(
            "zerotermux-next.json" to """{"format":"zerotermux-backup","name":"Termux"}""".toByteArray(),
            "data/data/com.termux/files/usr/bin/sh" to "#!/bin/sh\n".toByteArray(),
            "data/data/com.termux/files/home/.bashrc" to "export EDITOR=vi\n".toByteArray(),
        ),
    )

    // ---- tests ---------------------------------------------------------------------

    @Test
    fun distroClonePipesTheExportIntoANewEnvironment() = runBlocking {
        prootFiles()
        val backend = FakeBackend(listOf(prootEnv()))
        val pluginScopes = mutableListOf<Pair<Long, Long>>()
        var launches = 0
        val cloner = cloner(
            backend = backend,
            launch = { launches++; FakeProcess(distroPayload(), eof = true) },
            onPluginScope = { src, dst -> pluginScopes += src to dst },
        )

        val result = cloner.clone(prootEnv())

        assertEquals(EnvironmentClone.Outcome.Cloned, result.outcome)
        val newId = result.environmentId ?: error("clone produced no id")
        assertEquals(1, launches)
        // The new record copies the source's identity fields and gets the duplicate name.
        val clone = backend.snapshot.value.environments.single { it.id == newId }
        assertEquals(Distribution.Alpine, clone.distribution)
        assertEquals(RuntimeKind.PRoot, clone.runtime)
        assertEquals("Alpine (2)", clone.customName)
        assertEquals(EnvironmentStatus.Stopped, clone.status)
        assertNull(clone.lastUsedAt)
        // The unpacked tree landed whole, setup ran and the ready marker was written.
        val rootfs = File(filesDir, "environments/$newId/rootfs")
        assertEquals("#!/bin/sh\necho cloned\n", File(rootfs, "bin/sh").readText())
        assertEquals("clone me\n", File(rootfs, "home/user/note.txt").readText())
        assertTrue(File(rootfs, "etc/resolv.conf").isFile)
        assertTrue(File(rootfs, "etc/hosts").isFile)
        assertTrue(rootfsReadyMarker(filesDir, newId).isFile)
        // The source tree is untouched and the staging directory is gone.
        assertTrue(File(filesDir, "environments/10/rootfs/bin/tar").isFile)
        assertFalse(File(filesDir, "clone/$newId").exists())
        // The plugin scope copy ran once, source to clone.
        assertEquals(listOf(10L to newId), pluginScopes)
        assertTrue(cloner.states.value[10L] is CloneJob.Done)
    }

    @Test
    fun cloneUsesTheRequestedName() = runBlocking {
        prootFiles()
        val backend = FakeBackend(listOf(prootEnv()))
        val cloner = cloner(
            backend = backend,
            launch = { FakeProcess(distroPayload(), eof = true) },
        )

        val result = cloner.clone(prootEnv(), " nightly ")

        assertEquals(EnvironmentClone.Outcome.Cloned, result.outcome)
        val clone = backend.snapshot.value.environments.single { it.id == result.environmentId }
        assertEquals("nightly", clone.customName)
    }

    @Test
    fun termuxCloneRestoresThePrefixAndMarksItInstalled() = runBlocking {
        termuxFiles()
        val backend = FakeBackend(listOf(termuxEnvRecord()))
        val cloner = cloner(
            backend = backend,
            launch = { FakeProcess(termuxPayload(), eof = true) },
        )

        val result = cloner.clone(termuxEnvRecord())

        assertEquals(EnvironmentClone.Outcome.Cloned, result.outcome)
        val newId = result.environmentId!!
        val envDir = File(filesDir, "environments/$newId")
        assertEquals("#!/bin/sh\n", File(envDir, "files/usr/bin/sh").readText())
        assertEquals("export EDITOR=vi\n", File(envDir, "files/home/.bashrc").readText())
        assertTrue(File(envDir, "tcache").isDirectory)
        // markRestored wrote the second-stage marker, so the install state reads Installed.
        assertTrue(File(termuxStateDir(filesDir, newId), "second-stage.done").isFile)
        val clone = backend.snapshot.value.environments.single { it.id == newId }
        assertEquals(RuntimeKind.Termux, clone.runtime)
        assertEquals("Termux (2)", clone.customName)
        assertEquals(OsReleaseInfo.TERMUX, clone.osRelease)
        assertTrue(cloner.states.value[11L] is CloneJob.Done)
    }

    @Test
    fun runningEnvironmentIsRefusedBeforeAnyWork() = runBlocking {
        prootFiles()
        val running = prootEnv().copy(status = EnvironmentStatus.Running)
        val backend = FakeBackend(listOf(running))
        var launches = 0
        val cloner = cloner(backend = backend, launch = { launches++; FakeProcess(distroPayload(), eof = true) })

        val result = cloner.clone(running)

        assertEquals(EnvironmentClone.Outcome.NeedsStop, result.outcome)
        assertNull(result.environmentId)
        assertEquals(0, launches)
        assertEquals(1, backend.snapshot.value.environments.size)
        assertTrue(cloner.states.value.isEmpty())
    }

    @Test
    fun environmentWithALiveSessionIsRefused() = runBlocking {
        prootFiles()
        val sessions = FakeSessions().apply { live += 10L }
        val backend = FakeBackend(listOf(prootEnv()))
        var launches = 0
        val cloner = cloner(
            backend = backend,
            sessions = sessions,
            launch = { launches++; FakeProcess(distroPayload(), eof = true) },
        )

        val result = cloner.clone(prootEnv())

        assertEquals(EnvironmentClone.Outcome.NeedsStop, result.outcome)
        assertEquals(0, launches)
    }

    @Test
    fun runtimeThatCannotPackIsRefusedLikeExport() = runBlocking {
        val avf = LinuxEnvironment(
            id = 12L,
            distribution = Distribution.Alpine,
            runtime = RuntimeKind.Avf,
            storageBytes = null,
            status = EnvironmentStatus.Stopped,
        )
        val backend = FakeBackend(listOf(avf))
        var launches = 0
        val cloner = cloner(backend = backend, launch = { launches++; FakeProcess(distroPayload(), eof = true) })

        val result = cloner.clone(avf)

        assertEquals(EnvironmentClone.Outcome.Unsupported, result.outcome)
        assertEquals(0, launches)
        assertEquals(1, backend.snapshot.value.environments.size)
    }

    @Test
    fun rootfsEnvironmentWithoutFilesIsUnsupported() = runBlocking {
        // No environments/10/rootfs on disk: canExport's plan refuses, like an export would.
        val backend = FakeBackend(listOf(prootEnv()))
        val cloner = cloner(backend = backend, launch = { error("must not launch") })

        val result = cloner.clone(prootEnv())

        assertEquals(EnvironmentClone.Outcome.Unsupported, result.outcome)
        assertNull(result.environmentId)
        val state = cloner.states.value[10L]
        assertTrue(state is CloneJob.Failed && state.reason == CloneJob.Reason.Unsupported)
        assertEquals(1, backend.snapshot.value.environments.size)
    }

    @Test
    fun cancelRemovesThePartialEnvironment() = runBlocking {
        prootFiles()
        val backend = FakeBackend(listOf(prootEnv()))
        // The packer trickles so the clone is still mid-stream when cancel lands.
        val cloner = cloner(
            backend = backend,
            launch = { FakeProcess(distroPayloadStreaming(), eof = false, trickleMs = 5) },
        )

        val job = async { cloner.clone(prootEnv()) }
        withTimeout(10_000) {
            while (cloner.states.value[10L] !is CloneJob.Running) delay(10)
        }
        cloner.cancel(10L)
        val result = job.await()

        assertEquals(EnvironmentClone.Outcome.Cancelled, result.outcome)
        assertNull(result.environmentId)
        // The record and every file the clone produced are gone.
        assertEquals(1, backend.snapshot.value.environments.size)
        assertEquals(listOf("10"), File(filesDir, "environments").list()?.toList())
        assertFalse(File(filesDir, "clone").walkTopDown().any { it.isFile })
        val state = cloner.states.value[10L]
        assertTrue(state is CloneJob.Failed && state.reason == CloneJob.Reason.Cancelled)
    }

    @Test
    fun cloneAllRunsSequentiallyAndKeepsSelectionOrder() = runBlocking {
        prootFiles()
        termuxFiles()
        val running = prootEnv(id = 20L).copy(status = EnvironmentStatus.Running)
        prootFiles(20L)
        val backend = FakeBackend(listOf(prootEnv(), termuxEnvRecord(), running))
        val cloner = cloner(
            backend = backend,
            launch = { spec ->
                // The payload depends on which environment is packing: the Termux plan
                // packs usr/home under the com.termux prefix, the distro plan rootfs/.
                if (spec.arguments.any { it.contains("com.termux") } || spec.arguments.any { it.startsWith("data/data") }) {
                    FakeProcess(termuxPayload(), eof = true)
                } else {
                    FakeProcess(distroPayload(), eof = true)
                }
            },
        )

        val results = cloner.cloneAll(listOf(prootEnv(), running, termuxEnvRecord()))

        assertEquals(3, results.size)
        assertEquals(EnvironmentClone.Outcome.Cloned, results[0].outcome)
        assertEquals(EnvironmentClone.Outcome.NeedsStop, results[1].outcome)
        assertEquals(EnvironmentClone.Outcome.Cloned, results[2].outcome)
        assertEquals(listOf(10L, 20L, 11L), results.map { it.sourceId })
        // Both clones landed as separate records with their own duplicate names.
        val names = backend.snapshot.value.environments.mapNotNull { it.customName }
        assertTrue("Alpine (2)" in names)
        assertTrue("Termux (2)" in names)
    }

    @Test
    fun canCloneMirrorsCanExport() = runBlocking {
        prootFiles()
        val backend = FakeBackend(listOf(prootEnv()))
        val cloner = cloner(backend = backend, launch = { error("must not launch") })

        assertTrue(cloner.canClone(prootEnv()))
        // No rootfs on disk for id 99: the plan refuses, so canClone does too.
        assertFalse(cloner.canClone(prootEnv(99L)))
    }

    @Test
    fun failedUnpackRemovesTheRecordAndReportsIo() = runBlocking {
        prootFiles()
        val backend = FakeBackend(listOf(prootEnv()))
        // A tar stream with no rootfs/ members unpacks to zero files: Unsupported.
        val emptyPayload = tarBytes(listOf("zerotermux-next.json" to "{}".toByteArray()))
        val cloner = cloner(
            backend = backend,
            launch = { FakeProcess(emptyPayload, eof = true) },
        )

        val result = cloner.clone(prootEnv())

        assertEquals(EnvironmentClone.Outcome.Unsupported, result.outcome)
        assertNull(result.environmentId)
        assertEquals(1, backend.snapshot.value.environments.size)
        val state = cloner.states.value[10L]
        assertTrue(state is CloneJob.Failed && state.reason == CloneJob.Reason.Unsupported)
    }

    @Test
    fun insufficientSpaceIsRefusedBeforeCreatingRecord() = runBlocking {
        prootFiles()
        val backend = FakeBackend(listOf(prootEnv()))
        val cloner = cloner(
            backend = backend,
            launch = { error("must not launch") },
            freeSpace = { 1L },
        )

        val result = cloner.clone(prootEnv())

        assertEquals(EnvironmentClone.Outcome.NoSpace, result.outcome)
        assertNull(result.environmentId)
        assertEquals(1, backend.snapshot.value.environments.size)
        val state = cloner.states.value[10L]
        assertTrue(state is CloneJob.Failed && state.reason == CloneJob.Reason.Space)
    }
}
