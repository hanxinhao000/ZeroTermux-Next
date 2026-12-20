package dev.zerotermux.app

import dev.zerotermux.runtime.TEST_TERMUX_APP
import dev.zerotermux.plugins.region.RegionCallOrigin
import dev.zerotermux.access.AccessPermission
import dev.zerotermux.catalog.Catalog
import dev.zerotermux.catalog.CatalogOrigin
import dev.zerotermux.catalog.CatalogState
import dev.zerotermux.catalog.RootfsFormat
import dev.zerotermux.catalog.RootfsItem
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentClone
import dev.zerotermux.environment.EnvironmentFailure
import dev.zerotermux.environment.EnvironmentSnapshot
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.PluginRuntimeRef
import dev.zerotermux.environment.RootfsInstall
import dev.zerotermux.environment.RootfsSource
import dev.zerotermux.environment.RuntimeChecks
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeSupport
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.environment.data.EnvironmentBackend
import dev.zerotermux.environment.data.EnvironmentExporter
import dev.zerotermux.mcp.McpEnvironmentEdit
import dev.zerotermux.mcp.McpEnvironmentSpec
import dev.zerotermux.mcp.McpFailReason
import dev.zerotermux.mcp.McpImportSource
import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpProgress
import dev.zerotermux.mcp.McpProgressSink
import dev.zerotermux.mcp.McpRuntime
import dev.zerotermux.mcp.McpToolError
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PluginRuntimeContribution
import dev.zerotermux.plugins.PluginServices
import dev.zerotermux.runtime.ElfArchitecture
import dev.zerotermux.runtime.RuntimePaths
import dev.zerotermux.server.data.HttpReply
import dev.zerotermux.server.data.HttpRequestHead
import dev.zerotermux.server.data.McpBackupDownloadRoute
import dev.zerotermux.server.data.McpBackupUploadRoute
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Longest a test waits for an event it has already made certain will happen; only a hang reaches it. */
private const val HANG_GUARD_SECONDS = 60L

/** The app-side MCP environment mapping: list and details read the backend snapshot verbatim. */
class AppMcpEnvironmentOpsTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val filesDir: File by lazy { temporaryFolder.newFolder("files") }

    private val rootfs = RootfsSource(
        itemId = "debian-trixie",
        url = "debian.tar.zst",
        sha256 = "abc",
        size = 100,
        chunkSize = null,
        chunkSha256 = emptyList(),
        format = "rootfs-tar",
        compression = "zst",
        distribution = "debian",
        release = "trixie",
        installedSize = 200,
    )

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
        rootfs = rootfs,
        install = RootfsInstall.Installing(RootfsInstall.Phase.Download),
        failure = EnvironmentFailure.Install.Download,
    )

    private val backend = FakeBackend(
        EnvironmentSnapshot(
            environments = listOf(environment),
            terminals = listOf(
                TerminalSession(
                    id = 42,
                    environmentId = 7,
                    number = 2,
                    directory = "~",
                    lastCommand = "ls",
                    lastActiveAt = 333L,
                    runningProgram = "htop",
                    title = "build",
                ),
            ),
        ),
    )

    private val rootfsItem = RootfsItem(
        id = "debian-trixie",
        origin = CatalogOrigin.Official,
        version = "1",
        url = "debian.tar.zst",
        sha256 = "abc",
        size = 100,
        chunks = null,
        sharedBy = null,
        publishedAt = null,
        runtimes = null,
        name = LocalizedText(mapOf("en" to "Debian", "zh" to "Debian 中文")),
        summary = LocalizedText(mapOf("en" to "Stable")),
        distribution = "debian",
        release = "trixie",
        arch = listOf("arm64"),
        format = RootfsFormat.RootfsTar,
        compression = "zst",
        installedSize = 200,
        recommended = true,
    )
    private val catalogState = CatalogState.Ready(
        Catalog(schema = 1, generatedAt = 1, items = listOf(rootfsItem), skipped = emptyList()),
        cachedAt = null,
    )
    private val pluginContribution = PluginRuntimeContribution(
        ref = PluginRuntimeRef(pluginId = "demo", runtimeId = "run"),
        name = LocalizedText(mapOf("en" to "Run", "zh" to "运行")),
        pluginName = LocalizedText(mapOf("en" to "Demo", "zh" to "演示")),
    )
    private val cloneCalls = mutableListOf<String>()
    private var cloneResult = EnvironmentClone(7, 9, EnvironmentClone.Outcome.Cloned)
    private val importCalls = mutableListOf<String>()

    // The fake packer's script: each export test sets what its run should emit.
    private var exportPayload = ByteArray(0)
    private var exportExitCode = 0
    private var exportStderr = ""
    private var exportBlock = false
    private var exportTrickleMs = 0L
    // Counted down when a pack's stdout is first read: the job is registered and the packer launched.
    private val packerReading = CountDownLatch(1)

    private val exporter: EnvironmentExporter by lazy {
        EnvironmentExporter(
            filesDir = filesDir,
            paths = RuntimePaths(
                nativeLibraryDir = "/nonexistent",
                filesDir = filesDir.path,
                prootTempDir = File(filesDir, "tmp").path,
                chrootNgTempDir = File(filesDir, "cng-tmp").path,
                suPath = null,
                environment = mapOf("PATH" to "/system/bin:/system/xbin"),
                termuxApp = TEST_TERMUX_APP,
            ),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            appVersion = "test",
            deviceArch = ElfArchitecture.Arm64,
            chrootNgPackable = { false },
            suPathResolver = { null },
            startService = {},
            readMounts = { "" },
            launch = {
                FakeTarProcess(exportPayload, exportExitCode, exportStderr, exportBlock, exportTrickleMs, packerReading)
            },
            dispatcher = Dispatchers.IO,
        )
    }

    private val ops by lazy {
        AppMcpEnvironmentOps(
            backend = backend,
            distributionName = { it.name },
            catalogState = { catalogState },
            localeTag = "zh-CN",
            runtimeChecks = {
                RuntimeChecks(
                    chrootNg = RuntimeSupport.DeviceUnsupported,
                    chroot = RuntimeSupport.RootManagerGrantRequired("Magisk"),
                )
            },
            pluginRuntimeContributions = { listOf(pluginContribution) },
            cloneEnvironment = { environment, name ->
                cloneCalls += "clone:${environment.id}:$name"
                cloneResult
            },
            filesDir = filesDir,
            exporter = exporter,
            deviceArch = { ElfArchitecture.Arm64 },
            pinnedBootstrap = { null },
            restoreTermuxBackup = { id, archive, compression, _ ->
                importCalls += "restore:$id:${archive.name}:$compression"
            },
            installBootstrapArchive = { id, archive ->
                importCalls += "bootstrap:$id:${archive.name}"
            },
        )
    }

    @Test
    fun listMapsTheSharedEnvironmentSnapshot() = runBlocking {
        val result = ops.list()
        val list = (result as McpOpResult.Ok).value
        assertEquals(1, list.size)
        val item = list.single()
        assertEquals(7L, item.id)
        assertEquals("work", item.name)
        assertEquals("debian", item.distribution)
        assertEquals("chroot-ng", item.runtime)
        assertEquals("running", item.status)
        assertEquals("1.1 GB", item.storage)
        assertEquals("debian-trixie", item.rootfsItemId)
        assertEquals("installing", item.install)
        assertEquals("install_download", item.failure)
        assertEquals(222L, item.lastUsedAt)
        assertEquals(1, item.sessionCount)
    }

    @Test
    fun listOmitsStorageWhileSizeIsUnknown() = runBlocking {
        backend.updateSnapshot(
            EnvironmentSnapshot(
                environments = listOf(environment.copy(storageBytes = null)),
            ),
        )
        val item = (ops.list() as McpOpResult.Ok).value.single()
        assertNull(item.storage)
    }

    @Test
    fun detailsAddsShellsDeclaredRuntimesAndSessions() = runBlocking {
        val result = ops.details(7)
        val details = (result as McpOpResult.Ok).value
        assertEquals(listOf("proot", "chroot"), details.declaredRuntimes)
        assertEquals("/bin/sh", details.loginShell)
        assertEquals(listOf("/bin/sh", "/bin/bash"), details.availableShells)
        assertTrue(details.exportable)
        assertEquals(111L, details.startedAt)
        val session = details.sessions.single()
        assertEquals("42", session.id)
        assertEquals(2, session.number)
        assertEquals("build", session.title)
        assertEquals("htop", session.runningProgram)
    }

    @Test
    fun detailsUnknownEnvironmentIsNotFound() = runBlocking {
        val result = ops.details(99)
        val error = (result as McpOpResult.Failed).error
        assertEquals(McpToolError.NotFound("environment 99"), error)
    }

    @Test
    fun catalogMapsReadyRootfsEntriesInTheInterfaceLanguage() = runBlocking {
        val result = ops.catalog()
        val entry = (result as McpOpResult.Ok).value.single()
        assertEquals("debian-trixie", entry.id)
        assertEquals("Debian 中文", entry.name)
        assertEquals("Stable", entry.summary)
        assertEquals("debian", entry.distribution)
        assertEquals("trixie", entry.release)
        assertEquals(100L, entry.sizeBytes)
        assertEquals(200L, entry.installedSizeBytes)
        assertTrue(entry.recommended)
        assertEquals("official", entry.origin)
    }

    @Test
    fun startAndStopUseTheSharedBackend() = runBlocking {
        assertTrue(ops.start(7) is McpOpResult.Ok)
        assertTrue(ops.stop(7) is McpOpResult.Ok)
        assertEquals(listOf("start:7", "stop:7"), backend.calls)
    }

    @Test
    fun startUnknownEnvironmentIsNotFound() = runBlocking {
        val result = ops.start(99)
        assertEquals(McpToolError.NotFound("environment 99"), (result as McpOpResult.Failed).error)
        assertEquals(emptyList<String>(), backend.calls)
    }

    @Test
    fun runtimesUseTheDeviceChecksAndEnabledPluginContributions() = runBlocking {
        val runtimes = (ops.runtimes() as McpOpResult.Ok).value
        assertEquals(listOf("proot", "chroot-ng", "chroot", "plugin"), runtimes.map { it.runtime })
        assertEquals("supported", runtimes[0].support)
        assertEquals("device_unsupported", runtimes[1].support)
        assertEquals("grant_required", runtimes[2].support)
        assertEquals("Magisk", runtimes[2].managerName)
        assertEquals("demo/run", runtimes[3].ref)
        assertEquals("运行", runtimes[3].name)
        assertEquals("演示", runtimes[3].pluginName)
    }

    @Test
    fun createPassesTheCatalogSourceAndChosenRuntimeToTheBackend() = runBlocking {
        val result = ops.create(
            McpEnvironmentSpec(
                distribution = "debian",
                name = "mine",
                runtime = McpRuntime.ChrootNg,
                profileId = "dev",
                rootfsItemId = "debian-trixie",
            ),
        )
        assertEquals(8L, (result as McpOpResult.Ok).value)
        assertEquals(
            listOf("create:Debian:mine:ChrootNg::dev:debian-trixie:"),
            backend.calls,
        )
    }

    @Test
    fun createDefaultsToTheFirstRunnableRuntimeAndAcceptsPluginRuntime() = runBlocking {
        val created = ops.create(
            McpEnvironmentSpec(
                distribution = "debian",
                name = null,
                runtime = null,
                profileId = null,
                rootfsItemId = null,
            ),
        )
        assertEquals(8L, (created as McpOpResult.Ok).value)
        val plugin = ops.create(
            McpEnvironmentSpec(
                distribution = "debian",
                name = "plugin-env",
                runtime = McpRuntime.Plugin,
                profileId = null,
                rootfsItemId = "debian-trixie",
                pluginRuntime = "demo/run",
            ),
        )
        assertEquals(8L, (plugin as McpOpResult.Ok).value)
        assertEquals(
            listOf(
                "create:Debian:Debian:PRoot:::debian-trixie:",
                "create:Debian:plugin-env:Plugin:::debian-trixie:demo/run",
            ),
            backend.calls,
        )
    }

    @Test
    fun createRejectsAnUnknownPluginRuntime() = runBlocking {
        val result = ops.create(
            McpEnvironmentSpec(
                distribution = "debian",
                name = null,
                runtime = McpRuntime.Plugin,
                profileId = null,
                rootfsItemId = null,
                pluginRuntime = "demo/missing",
            ),
        )
        val error = (result as McpOpResult.Failed).error as McpToolError.Failed
        assertEquals(McpFailReason.InvalidArgument, error.reason)
        assertEquals(emptyList<String>(), backend.calls)
    }

    @Test
    fun installAndCancelInstallUseTheSharedBackend() = runBlocking {
        assertTrue(ops.install(7) is McpOpResult.Ok)
        assertTrue(ops.cancelInstall(7) is McpOpResult.Ok)
        assertEquals(listOf("install:7", "cancelInstall:7"), backend.calls)
    }

    @Test
    fun installUnknownEnvironmentIsNotFound() = runBlocking {
        val result = ops.install(99)
        assertEquals(McpToolError.NotFound("environment 99"), (result as McpOpResult.Failed).error)
        assertEquals(emptyList<String>(), backend.calls)
    }

    @Test
    fun editAppliesRuntimeNameAndProfileThroughTheBackend() = runBlocking {
        val result = ops.edit(
            7,
            McpEnvironmentEdit(
                name = "renamed",
                runtime = McpRuntime.PRoot,
                profileId = "",
            ),
        )
        assertTrue(result is McpOpResult.Ok)
        assertEquals(
            listOf("setRuntime:7:PRoot", "rename:7:renamed", "setProfile:7:null"),
            backend.calls,
        )
    }

    @Test
    fun editRejectsBlankNameAndUnsupportedRuntimeFamily() = runBlocking {
        val blank = ops.edit(7, McpEnvironmentEdit(name = " ", runtime = null, profileId = null))
        assertEquals(McpFailReason.InvalidArgument, ((blank as McpOpResult.Failed).error as McpToolError.Failed).reason)

        val termux = ops.edit(7, McpEnvironmentEdit(name = null, runtime = McpRuntime.Termux, profileId = null))
        val error = (termux as McpOpResult.Failed).error as McpToolError.Failed
        assertEquals(McpFailReason.Unsupported, error.reason)
        assertEquals(emptyList<String>(), backend.calls)
    }

    @Test
    fun repairDeleteAndDeleteAllUseTheSharedBackend() = runBlocking {
        assertTrue(ops.repair(7) is McpOpResult.Ok)
        assertTrue(ops.delete(7) is McpOpResult.Ok)
        assertTrue(ops.deleteAll(setOf(7)) is McpOpResult.Ok)
        assertEquals(listOf("repair:7", "delete:7", "deleteAll:7"), backend.calls)
    }

    @Test
    fun deleteUnknownEnvironmentIsNotFound() = runBlocking {
        val result = ops.delete(99)
        assertEquals(McpToolError.NotFound("environment 99"), (result as McpOpResult.Failed).error)
        assertEquals(emptyList<String>(), backend.calls)
    }

    @Test
    fun cloneReturnsTheNewEnvironmentId() = runBlocking {
        val result = ops.clone(7, "copy")
        assertEquals(9L, (result as McpOpResult.Ok).value)
        assertEquals(listOf("clone:7:copy"), cloneCalls)
    }

    @Test
    fun cloneThatNeedsAStopReportsBusy() = runBlocking {
        cloneResult = EnvironmentClone(7, null, EnvironmentClone.Outcome.NeedsStop)
        val result = ops.clone(7, null)
        val error = (result as McpOpResult.Failed).error as McpToolError.Failed
        assertEquals(McpFailReason.Busy, error.reason)
        assertEquals(listOf("clone:7:null"), cloneCalls)
    }

    @Test
    fun exportPacksTheEnvironmentIntoTheStagingDirectory() = runBlocking {
        show(stoppedEnv())
        rootfsEnv(7)
        exportPayload = tarBytes(
            listOf(
                "zerotermux-next.json" to "{}".toByteArray(),
                "rootfs/bin/sh" to "#!/bin/sh\n".toByteArray(),
            ),
        )
        val result = ops.export(7, null)
        val exported = (result as McpOpResult.Ok).value
        assertTrue(exported.fileName.endsWith(McpBackupDownloadRoute.TICKET_SUFFIX))
        val staged = File(filesDir, "mcp-exports").listFiles()!!.single()
        assertTrue(staged.isFile)
        assertEquals(staged.length(), exported.sizeBytes)
        assertTrue(exported.sizeBytes > 0)
    }

    @Test
    fun exportReportsPackedProgressToTheSink() = runBlocking {
        show(stoppedEnv())
        rootfsEnv(7)
        // Incompressible input plus paced reads keep the pack in its Running states
        // long enough for the progress collector to observe them.
        exportPayload = ByteArray(4 shl 20).also { kotlin.random.Random(7).nextBytes(it) }
        exportTrickleMs = 15
        val reports = mutableListOf<McpProgress>()
        val result = ops.export(7, McpProgressSink { reports += it })
        assertTrue(result is McpOpResult.Ok)
        assertTrue(reports.any { it.message == "Packing the backup" })
        assertTrue(reports.any { it.message?.startsWith("Packed") == true })
        assertTrue(reports.all { it.fraction == null })
    }

    @Test
    fun exportRefusesARunningEnvironment() = runBlocking {
        // The shared fixture environment is Running.
        val result = ops.export(7, null)
        val error = (result as McpOpResult.Failed).error as McpToolError.Failed
        assertEquals(McpFailReason.Busy, error.reason)
    }

    @Test
    fun exportWhileOneIsRunningIsBusy() = runBlocking {
        show(stoppedEnv())
        rootfsEnv(7)
        exportPayload = ByteArray(1024)
        exportBlock = true
        val first = async { ops.export(7, null) }
        // Waits for the packer to be reading rather than polling the clock: how long the
        // plan and launch take depends on the machine, the order of events does not. The
        // bound only guards against a hang.
        assertTrue(withContext(Dispatchers.IO) { packerReading.await(HANG_GUARD_SECONDS, TimeUnit.SECONDS) })
        assertTrue(exporter.exporting(7))
        val second = ops.export(7, null)
        val error = (second as McpOpResult.Failed).error as McpToolError.Failed
        assertEquals(McpFailReason.Busy, error.reason)
        exporter.cancel(7)
        assertTrue(withTimeout(HANG_GUARD_SECONDS * 1_000) { first.await() } is McpOpResult.Failed)
    }

    @Test
    fun exportUnknownEnvironmentIsNotFound() = runBlocking {
        val result = ops.export(99, null)
        assertEquals(McpToolError.NotFound("environment 99"), (result as McpOpResult.Failed).error)
    }

    @Test
    fun exportRefusesAnUnpackableRuntime() = runBlocking {
        show(environment.copy(runtime = RuntimeKind.Avf, status = EnvironmentStatus.Stopped))
        val result = ops.export(7, null)
        val error = (result as McpOpResult.Failed).error as McpToolError.Failed
        assertEquals(McpFailReason.Unsupported, error.reason)
    }

    @Test
    fun exportPackFailureMapsToUnknownAndDropsThePartialFile() = runBlocking {
        show(stoppedEnv())
        rootfsEnv(7)
        exportPayload = tarBytes(listOf("x" to "y".toByteArray()))
        exportExitCode = 3
        exportStderr = "tar: boom\n"
        val result = ops.export(7, null)
        val error = (result as McpOpResult.Failed).error as McpToolError.Failed
        assertEquals(McpFailReason.Unknown, error.reason)
        assertEquals("the backup pack failed", error.detail)
        assertTrue(File(filesDir, "mcp-exports").listFiles()!!.isEmpty())
    }

    // ---- import ---------------------------------------------------------------

    @Test
    fun importsAnUploadedArchiveOnceAndHandsItToTheInstaller() = runBlocking {
        val payload = gzTar(
            listOf(
                "zerotermux-next.json" to (
                    """{"format":"zerotermux-rootfs","name":"Uploaded Debian",""" +
                        """"distribution":"debian","arch":"arm64","runtime":"proot"}"""
                    ).toByteArray(),
                "rootfs/etc/os-release" to "ID=debian\n".toByteArray(),
            ),
        )
        val staging = McpBackupUploadRoute.staging(filesDir)
        val route = McpBackupUploadRoute(staging)
        val endpoint = "/mcp/test/backups/upload"
        val head = HttpRequestHead(
            method = "POST",
            target = endpoint,
            path = endpoint,
            version = "HTTP/1.1",
            headers = listOf("Content-Type" to "application/octet-stream"),
            contentLength = payload.size.toLong(),
            chunked = false,
            expectContinue = false,
        )
        val reply = route.route(head, "test", AccessPermission(fullAccess = true)) { output, _ ->
            output.write(payload)
        } as HttpReply.Fixed
        val source = McpImportSource(JSONObject(reply.body!!.toString(Charsets.UTF_8)).getString("path"))
        val stagedFile = staging.directory.listFiles()!!.single()

        assertTrue(ops.import(McpImportSource(stagedFile.absolutePath), null) is McpOpResult.Failed)
        val imported = ops.import(source, null)
        assertEquals(8L, (imported as McpOpResult.Ok).value)
        assertFalse(stagedFile.exists())
        val pickedFile = File(filesDir, "picked-backups").listFiles()!!.single()
        assertArrayEquals(payload, pickedFile.readBytes())
        assertTrue(ops.import(source, null) is McpOpResult.Failed)
        assertEquals(listOf("create:Debian:Uploaded Debian:PRoot:::backup-import:"), backend.calls)
    }

    @Test
    fun importsAnUploadedArchiveWithCustomNameAndDedupes() = runBlocking {
        val payload = gzTar(
            listOf(
                "zerotermux-next.json" to (
                    """{"format":"zerotermux-rootfs","name":"Uploaded Debian",""" +
                        """"distribution":"debian","arch":"arm64","runtime":"proot"}"""
                    ).toByteArray(),
                "rootfs/etc/os-release" to "ID=debian\n".toByteArray(),
            ),
        )
        val staging = McpBackupUploadRoute.staging(filesDir)
        val route = McpBackupUploadRoute(staging)
        val endpoint = "/mcp/test/backups/upload"
        val head = HttpRequestHead(
            method = "POST",
            target = endpoint,
            path = endpoint,
            version = "HTTP/1.1",
            headers = listOf("Content-Type" to "application/octet-stream"),
            contentLength = payload.size.toLong(),
            chunked = false,
            expectContinue = false,
        )
        val reply = route.route(head, "test", AccessPermission(fullAccess = true)) { output, _ ->
            output.write(payload)
        } as HttpReply.Fixed
        val path = JSONObject(reply.body!!.toString(Charsets.UTF_8)).getString("path")

        val imported = ops.import(McpImportSource(path, name = "work"), null)
        assertEquals(8L, (imported as McpOpResult.Ok).value)
        assertEquals(listOf("create:Debian:work (2):PRoot:::backup-import:"), backend.calls)
    }

    @Test
    fun importDistroBackupCreatesEnvironmentWithFileSource() = runBlocking {
        val archive = importArchive(
            "debian-backup.tar.gz",
            gzTar(
                listOf(
                    "zerotermux-next.json" to (
                        """{"format":"zerotermux-rootfs","schema":1,""" +
                            """"name":"Imported Debian","distribution":"debian","release":"trixie",""" +
                            """"arch":"arm64","runtime":"proot","createdAt":1730000000000,"appVersion":"test"}"""
                        ).toByteArray(),
                    "rootfs/etc/os-release" to "ID=debian\nVERSION_ID=trixie\n".toByteArray(),
                    "rootfs/bin/sh" to "#!/bin/sh\n".toByteArray(),
                ),
            ),
        )
        val reports = mutableListOf<McpProgress>()
        val result = ops.import(McpImportSource(archive.absolutePath), McpProgressSink { reports += it })
        assertEquals(8L, (result as McpOpResult.Ok).value)
        assertEquals(
            listOf("create:Debian:Imported Debian:PRoot:::backup-import:"),
            backend.calls,
        )
        assertTrue(importCalls.isEmpty())
        assertTrue(reports.any { it.message == "Checking the backup" })
    }

    @Test
    fun importDistroBackupPicksTheRecordedRuntimeAndDedupesTheName() = runBlocking {
        // "work" is the shared fixture's name, so the import lands as "work (2)"; the
        // manifest records chroot-ng, which the probe reports verbatim.
        val archive = importArchive(
            "second.tar.gz",
            gzTar(
                listOf(
                    "zerotermux-next.json" to (
                        """{"format":"zerotermux-rootfs","name":"work",""" +
                            """"distribution":"debian","arch":"arm64","runtime":"chroot-ng"}"""
                        ).toByteArray(),
                    "rootfs/etc/os-release" to "ID=debian\n".toByteArray(),
                ),
            ),
        )
        val result = ops.import(McpImportSource(archive.absolutePath), null)
        assertEquals(8L, (result as McpOpResult.Ok).value)
        assertEquals(
            listOf("create:Debian:work (2):ChrootNg:::backup-import:"),
            backend.calls,
        )
    }

    @Test
    fun importTermuxBackupCreatesEnvironmentAndQueuesTheRestore() = runBlocking {
        val archive = importArchive(
            "termux.tar.gz",
            gzTar(
                listOf(
                    "zerotermux-next.json" to """{"format":"zerotermux-backup","name":"Old Phone"}"""
                        .toByteArray(),
                    "data/data/com.termux/files/usr/bin/sh" to "#!/bin/sh\n".toByteArray(),
                    "data/data/com.termux/files/home/notes.txt" to "hi\n".toByteArray(),
                ),
            ),
        )
        val result = ops.import(McpImportSource(archive.absolutePath), null)
        assertEquals(8L, (result as McpOpResult.Ok).value)
        assertEquals(listOf("create:Termux:Old Phone:Termux::::"), backend.calls)
        assertEquals(listOf("restore:8:${archive.name}:gz"), importCalls)
    }

    @Test
    fun importRefusesAPathOutsideTheAppStorage() = runBlocking {
        val outside = File(temporaryFolder.root, "outside.tar.gz")
        outside.writeBytes(gzTar(listOf("x" to "y".toByteArray())))
        for (path in listOf(outside.absolutePath, "../outside.tar.gz", "/etc/passwd")) {
            val result = ops.import(McpImportSource(path), null)
            val error = (result as McpOpResult.Failed).error as McpToolError.Failed
            assertEquals(McpFailReason.InvalidArgument, error.reason)
        }
        assertTrue(backend.calls.isEmpty())
        assertTrue(importCalls.isEmpty())
    }

    @Test
    fun importRefusesAMissingOrEmptyFile() = runBlocking {
        val missing = File(filesDir, "gone.tar.gz")
        val missingResult = ops.import(McpImportSource(missing.absolutePath), null)
        assertEquals(
            McpFailReason.InvalidArgument,
            ((missingResult as McpOpResult.Failed).error as McpToolError.Failed).reason,
        )
        // An empty file never reaches the probe: the size check refuses it first.
        val empty = importArchive("empty.tar.gz", ByteArray(0))
        val emptyResult = ops.import(McpImportSource(empty.absolutePath), null)
        assertEquals(
            McpFailReason.InvalidArgument,
            ((emptyResult as McpOpResult.Failed).error as McpToolError.Failed).reason,
        )
        assertTrue(backend.calls.isEmpty())
    }

    @Test
    fun importRefusesAnUnrecognizedFile() = runBlocking {
        val archive = importArchive("notes.txt", "just some text\n".toByteArray())
        val result = ops.import(McpImportSource(archive.absolutePath), null)
        val error = (result as McpOpResult.Failed).error as McpToolError.Failed
        assertEquals(McpFailReason.Unsupported, error.reason)
        assertEquals("the file is not a backup this app can import", error.detail)
        assertTrue(backend.calls.isEmpty())
    }

    @Test
    fun importRefusesABackupForAnotherArchitecture() = runBlocking {
        val archive = importArchive(
            "x86.tar.gz",
            gzTar(
                listOf(
                    "zerotermux-next.json" to (
                        """{"format":"zerotermux-rootfs","name":"PC",""" +
                            """"distribution":"debian","arch":"x86_64","runtime":"proot"}"""
                        ).toByteArray(),
                    "rootfs/etc/os-release" to "ID=debian\n".toByteArray(),
                ),
            ),
        )
        val result = ops.import(McpImportSource(archive.absolutePath), null)
        val error = (result as McpOpResult.Failed).error as McpToolError.Failed
        assertEquals(McpFailReason.Unsupported, error.reason)
        assertTrue(error.detail?.contains("x86_64") == true)
        assertTrue(error.detail?.contains("arm64") == true)
        assertTrue(backend.calls.isEmpty())
    }

    // ---- export/import fixtures ----------------------------------------------

    /** A file inside filesDir, the only place environments/import accepts archives from. */
    private fun importArchive(name: String, bytes: ByteArray): File =
        File(filesDir, name).apply { writeBytes(bytes) }

    private fun gzTar(entries: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { gzip ->
            TarArchiveOutputStream(gzip).use { tar ->
                entries.forEach { (name, content) ->
                    val entry = TarArchiveEntry(name).apply { size = content.size.toLong() }
                    tar.putArchiveEntry(entry)
                    tar.write(content)
                    tar.closeArchiveEntry()
                }
            }
        }
        return out.toByteArray()
    }

    private fun show(vararg envs: LinuxEnvironment) {
        backend.updateSnapshot(EnvironmentSnapshot(environments = envs.toList()))
    }

    private fun stoppedEnv(id: Long = 7) = environment.copy(
        id = id,
        runtime = RuntimeKind.PRoot,
        status = EnvironmentStatus.Stopped,
    )

    /** The on-disk shape a usable PRoot environment has: a rootfs with a tar inside. */
    private fun rootfsEnv(id: Long) {
        val rootfsDir = File(filesDir, "environments/$id/rootfs")
        File(rootfsDir, "bin").mkdirs()
        File(rootfsDir, "bin/tar").writeText("#!/bin/sh\n")
        File(rootfsDir, "etc").mkdirs()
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

    /** An input stream that serves [payload] then either ends or blocks until closed. */
    private class FakeInput(
        private val payload: ByteArray,
        private val block: Boolean,
        private val trickleMs: Long,
        private val reading: CountDownLatch,
    ) : InputStream() {
        private var pos = 0
        @Volatile var closed = false

        override fun read(): Int {
            val one = ByteArray(1)
            val n = read(one, 0, 1)
            return if (n < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            reading.countDown()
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

    /** A process whose stdout is [payload]; [block] decides whether it then stalls. */
    private class FakeTarProcess(
        payload: ByteArray,
        private val exitCode: Int,
        stderrText: String,
        block: Boolean,
        trickleMs: Long,
        reading: CountDownLatch,
    ) : Process() {
        private val input = FakeInput(payload, block, trickleMs, reading)
        private val stdin = ByteArrayOutputStream()
        private val stderr = ByteArrayInputStream(stderrText.toByteArray(Charsets.UTF_8))
        private val done = CountDownLatch(1)
        @Volatile var destroyed = false

        init {
            if (!block) done.countDown()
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

    private class FakeBackend(
        snapshot: EnvironmentSnapshot,
    ) : EnvironmentBackend {
        val calls = mutableListOf<String>()
        private val flow = MutableStateFlow(snapshot)
        override val snapshot: StateFlow<EnvironmentSnapshot> get() = flow

        fun updateSnapshot(value: EnvironmentSnapshot) {
            flow.value = value
        }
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
        ): Long {
            calls += "create:${distribution.name}:$name:$runtime:" +
                "${declaredRuntimes?.joinToString(",") { it.name }.orEmpty()}:" +
                "${profileId.orEmpty()}:${rootfs?.itemId.orEmpty()}:" +
                pluginRuntime?.let { "${it.pluginId}/${it.runtimeId}" }.orEmpty()
            return 8
        }
        override fun addTermuxEnvironment(): Long = 0
        override fun cloneEnvironment(source: LinuxEnvironment, name: String): Long? = null
        override fun rename(id: Long, name: String) {
            calls += "rename:$id:$name"
        }
        override fun clearName(id: Long) {
            calls += "clearName:$id"
        }
        override fun setRuntime(id: Long, runtime: RuntimeKind): Boolean {
            calls += "setRuntime:$id:$runtime"
            return true
        }
        override fun setProfile(id: Long, profileId: String?) {
            calls += "setProfile:$id:${profileId ?: "null"}"
        }
        override fun forgetProfile(profileId: String) = Unit
        override suspend fun delete(id: Long): Boolean {
            calls += "delete:$id"
            return true
        }
        override suspend fun deleteAll(ids: Set<Long>): Boolean {
            calls += "deleteAll:${ids.sorted().joinToString(",")}"
            return true
        }
        override suspend fun cancelInstall(id: Long) {
            calls += "cancelInstall:$id"
        }
        override fun install(id: Long) {
            calls += "install:$id"
        }
        override fun resumeInstalls() = Unit
        override suspend fun availableShells(id: Long): List<String>? = listOf("/bin/sh", "/bin/bash")
        override suspend fun loginShell(id: Long): String? = "/bin/sh"
        override suspend fun setLoginShell(id: Long, shell: String): Boolean = false
    }
}
