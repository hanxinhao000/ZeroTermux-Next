package dev.zerotermux.environment.data

import com.github.luben.zstd.ZstdInputStream
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.ExportJob
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.runtime.ElfArchitecture
import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.runtime.RuntimePaths
import dev.zerotermux.runtime.data.ChrootLaunch
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The exporter's contract: the tar stream it pipes into zstd is a readable backup package,
 * and cancel kills the packer instead of leaving a half-written file looking finished.
 */
class EnvironmentExporterTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var filesDir: File

    @Before
    fun setUp() {
        filesDir = temporaryFolder.newFolder("files")
    }

    private fun paths(suPath: String? = null) = RuntimePaths(
        nativeLibraryDir = "/nonexistent",
        filesDir = filesDir.path,
        prootTempDir = File(filesDir, "tmp").path,
        chrootNgTempDir = File(filesDir, "cng-tmp").path,
        suPath = suPath,
        environment = mapOf("PATH" to "/system/bin:/system/xbin"),
    )

    private fun environment(id: Long = 99L) = LinuxEnvironment(
        id = id,
        distribution = Distribution.Alpine,
        runtime = RuntimeKind.PRoot,
        storageBytes = null,
        status = EnvironmentStatus.Stopped,
    )

    private fun termuxEnvironment(id: Long = 98L) = LinuxEnvironment(
        id = id,
        distribution = Distribution.Termux,
        runtime = RuntimeKind.Termux,
        storageBytes = null,
        status = EnvironmentStatus.Stopped,
    )

    /** The on-disk shape a usable Termux environment has: prefix with tar plus a home. */
    private fun termuxEnv(id: Long = 98L) {
        val envDir = File(filesDir, "environments/$id")
        File(envDir, "usr/bin").mkdirs()
        File(envDir, "usr/bin/tar").writeText("#!/bin/sh\n")
        File(envDir, "home").mkdirs()
    }

    /** An input stream that serves [payload] then either ends or blocks until closed. */
    private class FakeInput(
        private val payload: ByteArray,
        private val block: Boolean,
        private val trickleMs: Long = 0,
    ) : java.io.InputStream() {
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
            // Paced reads keep an export alive long enough for a state collector to see
            // the Running figures; instant payloads can finish before one is delivered.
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
        stderrText: String = "",
        trickleMs: Long = 0,
    ) : Process() {
        private val input = FakeInput(payload, block = !eof, trickleMs = trickleMs)
        private val stdin = ByteArrayOutputStream()
        private val stderr = ByteArrayInputStream(stderrText.toByteArray(Charsets.UTF_8))
        private val done = CountDownLatch(1)
        @Volatile var destroyed = false

        init {
            if (eof) done.countDown()
        }

        override fun getInputStream() = input
        override fun getOutputStream() = stdin
        override fun getErrorStream() = stderr

        /** Whatever the export fed the packer's stdin — a su spec's script, for chroot. */
        fun stdinText(): String = String(stdin.toByteArray(), Charsets.UTF_8)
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

    private fun exporter(
        paths: RuntimePaths = paths(),
        chrootNgPackable: suspend () -> Boolean = { false },
        suPathResolver: () -> String? = { paths.suPath },
        launch: (dev.zerotermux.runtime.LaunchSpec) -> Process,
    ) = EnvironmentExporter(
        filesDir = filesDir,
        paths = paths,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        appVersion = "test",
        deviceArch = ElfArchitecture.Arm64,
        chrootNgPackable = chrootNgPackable,
        suPathResolver = suPathResolver,
        startService = {},
        readMounts = { "" },
        launch = launch,
        dispatcher = Dispatchers.IO,
    )

    private fun rootfsEnv() {
        val rootfs = File(filesDir, "environments/99/rootfs")
        File(rootfs, "bin").mkdirs()
        File(rootfs, "bin/tar").writeText("#!/bin/sh\n")
        File(rootfs, "etc").mkdirs()
        File(rootfs, "etc/os-release").writeText("ID=alpine\n")
    }

    @Test
    fun exportWritesAZstPackageTheProbeCanRead() = runBlocking {
        rootfsEnv()
        val payload = tarBytes(
            listOf(
                "zerotermux-next.json" to """{"format":"zerotermux-rootfs","name":"Alpine"}""".toByteArray(),
                "rootfs/bin/sh" to "#!/bin/sh\n".toByteArray(),
            ),
        )
        val exporter = exporter { FakeProcess(payload, eof = true) }
        val out = File(filesDir, "out.tar.zst")
        var deletes = 0
        val ok = exporter.export(environment(), "Alpine", { FileOutputStream(out) }, { deletes++; true })
        assertTrue("export state: ${exporter.states.value}", ok)
        assertEquals(0, deletes)
        // The package unpacks to the same members the fake process emitted.
        val names = mutableListOf<String>()
        ZstdInputStream(out.inputStream().buffered()).use { zst ->
            TarArchiveInputStream(zst).use { tar ->
                var entry = tar.nextEntry
                while (entry != null) {
                    names += entry.name
                    entry = tar.nextEntry
                }
            }
        }
        assertTrue(names.contains("zerotermux-next.json"))
        assertTrue(names.contains("rootfs/bin/sh"))
    }

    @Test
    fun exportProgressCountsCompressedBytesWritten() = runBlocking {
        rootfsEnv()
        // Incompressible input well past the LZMA2 chunk size (the 2 MiB dictionary):
        // xz then emits compressed bytes while the feed is still running, so Running
        // states carry real packedBytes. A smaller or compressible payload stays
        // buffered inside the encoder until close and progress would read ~0 — and a
        // stream that counted each byte twice would overshoot the finished file.
        val payload = ByteArray(6 shl 20).also { kotlin.random.Random(7).nextBytes(it) }
        val exporter = exporter { FakeProcess(payload, eof = true, trickleMs = 5) }
        val out = File(filesDir, "progress.tar.xz")
        val seen = mutableListOf<Long>()
        // Subscribed before the export starts and unconfined: a lazily started collector
        // could miss the running states entirely.
        val collect = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            exporter.states.collect { states ->
                (states[99L] as? ExportJob.Running)?.packedBytes?.let { seen += it }
            }
        }
        val ok = exporter.export(environment(), "Alpine", { FileOutputStream(out) }, { true })
        collect.cancel()
        assertTrue("export state: ${exporter.states.value}", ok)
        assertTrue("no Running state observed", seen.isNotEmpty())
        val peak = seen.maxOrNull() ?: 0
        // packedBytes is the compressed stream actually written to the document, so it
        // can never exceed the finished file — and it must get meaningfully close to it.
        assertTrue(
            "progress $peak should track compressed output ${out.length()}, " +
                "not exceed it",
            peak <= out.length() && peak >= out.length() / 4,
        )
    }

    @Test
    fun cancelStopsTheExportAndReportsCancelled() = runBlocking {
        rootfsEnv()
        // The pipe stays open: without cancel the read would block forever.
        val exporter = exporter { FakeProcess(byteArrayOf(1, 2, 3), eof = false) }
        val out = File(filesDir, "out-cancel.tar.zst")
        var deletes = 0
        val job = async {
            exporter.export(environment(), "Alpine", { FileOutputStream(out) }, { deletes++; true })
        }
        withTimeout(10_000) {
            while (!exporter.exporting(99L)) kotlinx.coroutines.delay(10)
        }
        exporter.cancel(99L)
        assertEquals(false, job.await())
        val state = exporter.states.value[99L]
        assertTrue(state is ExportJob.Failed && state.reason == ExportJob.Reason.Cancelled)
        assertEquals(1, deletes)
    }

    @Test
    fun cancelBeforeThePackerLaunchesEndsAsCancelled() = runBlocking {
        rootfsEnv()
        // Cancelling while the destination opens lands before the packer process exists;
        // the export must end as cancelled instead of letting the process run on. The fake
        // packer ends cleanly so a lost cancel fails the assertion instead of hanging.
        var launches = 0
        val exporter = exporter {
            launches++
            FakeProcess(byteArrayOf(1, 2, 3), eof = true)
        }
        var deletes = 0
        val job = async {
            exporter.export(
                environment(), "Alpine",
                {
                    exporter.cancel(99L)
                    FileOutputStream(File(filesDir, "out-early-cancel.tar.zst"))
                },
                { deletes++; true },
            )
        }
        val ok = withTimeout(10_000) { job.await() }
        assertEquals(false, ok)
        assertEquals(0, launches)
        val state = exporter.states.value[99L]
        assertTrue(state is ExportJob.Failed && state.reason == ExportJob.Reason.Cancelled)
        assertEquals(1, deletes)
    }

    @Test
    fun exportCompressionProducesAStandardZstdFrame() {
        // Every export is a plain zstd frame — any zstd reader opens it — and the frame
        // checksum keeps the integrity guarantee xz's CRC64 gave. Workers fan the jobs
        // across spare cores but stay inside one frame.
        val payload = ByteArray(1 shl 20) { (it % 251).toByte() }
        val out = java.io.ByteArrayOutputStream()
        EnvironmentExporter.exportCompressor(out).use { it.write(payload) }
        val packed = out.toByteArray()
        assertTrue(packed.size >= 4)
        assertEquals(0x28, packed[0].toInt() and 0xFF)
        assertEquals(0xB5, packed[1].toInt() and 0xFF)
        assertEquals(0x2F, packed[2].toInt() and 0xFF)
        assertEquals(0xFD, packed[3].toInt() and 0xFF)
        val restored = ZstdInputStream(java.io.ByteArrayInputStream(packed)).use { it.readBytes() }
        assertTrue(restored.contentEquals(payload))
    }

    @Test
    fun exportZstdWorkersStayBounded() {
        val workers = EnvironmentExporter.exportZstdWorkers()
        assertTrue(
            "workers=$workers",
            workers in 1..EnvironmentExporter.EXPORT_ZSTD_MAX_WORKERS,
        )
    }

    @Test
    fun exportWithoutRootfsIsUnsupported() = runBlocking {
        val exporter = exporter { error("must not launch") }
        var deletes = 0
        val ok = exporter.export(
            environment(), "Alpine",
            { FileOutputStream(File(filesDir, "x")) },
            { deletes++; true },
        )
        assertEquals(false, ok)
        val state = exporter.states.value[99L]
        assertTrue(state is ExportJob.Failed && state.reason == ExportJob.Reason.Unsupported)
        assertEquals(1, deletes)
    }

    @Test
    fun failedExportDeletesThePickedDocument() = runBlocking {
        rootfsEnv()
        val exporter = exporter { FakeProcess(byteArrayOf(1, 2, 3), eof = true) }
        var deletes = 0
        val ok = exporter.export(
            environment(), "Alpine",
            { error("destination refused") },
            { deletes++; true },
        )
        assertEquals(false, ok)
        assertEquals(1, deletes)
    }

    @Test
    fun undeletableDocumentTurnsTheFailureIntoIo() = runBlocking {
        val exporter = exporter { error("must not launch") }
        val ok = exporter.export(
            environment(), "Alpine",
            { FileOutputStream(File(filesDir, "x")) },
            { false },
        )
        assertEquals(false, ok)
        val state = exporter.states.value[99L]
        assertTrue(state is ExportJob.Failed && state.reason == ExportJob.Reason.Io)
    }

    @Test
    fun chrootExportRunsHostTarThroughSuStdin() = runBlocking {
        // A chroot rootfs needs no guest tar: the packer is su running host tar, and
        // the command reaches the root shell on stdin — never through `-c`, which su
        // implementations handle differently. Host tar cannot store unix sockets, so
        // the script first lists them for a -X exclude file and logs the raw list.
        val envDir = File(filesDir, "environments/98")
        File(envDir, "rootfs/bin").mkdirs()
        File(envDir, "rootfs/etc").mkdirs()
        var spec: LaunchSpec? = null
        var process: FakeProcess? = null
        var gateDuringLaunch = false
        val exporter = exporter(
            launch = { s ->
                spec = s
                // Session and plugin launches refuse the environment while its
                // export runs, so no ruri mount can land mid-pack.
                gateDuringLaunch = ExportGate.exporting(98L)
                FakeProcess(byteArrayOf(1, 2, 3), eof = true).also { process = it }
            },
            paths = paths(suPath = "/system/bin/su"),
        )
        val ok = exporter.export(
            environment(98L).copy(runtime = RuntimeKind.Chroot), "Alpine",
            { FileOutputStream(File(filesDir, "chroot.tar.zst")) },
            { true },
        )
        assertTrue("export state: ${exporter.states.value}", ok)
        assertTrue("export gate during launch", gateDuringLaunch)
        assertFalse("export gate after export", ExportGate.exporting(98L))
        val su = spec!!
        assertEquals("/system/bin/su", su.executable)
        assertTrue(su.arguments.isEmpty())
        assertEquals(mapOf("PATH" to "/system/bin:/system/xbin"), su.environment)
        val script = su.stdinScript!!
        val lines = script.lines()
        assertTrue(lines[0].startsWith("cd "))
        assertTrue(lines[0].contains(envDir.path))
        // find lists sockets under every packed top into the raw file; awk turns them
        // into escaped -X patterns; tar keeps the same member argv plus the exclude.
        assertTrue(lines[1].startsWith("find rootfs/bin rootfs/etc -type s -print > "))
        assertTrue(lines[1].contains("export-98-sockets.txt"))
        assertTrue(lines[1].endsWith("|| exit ${'$'}?"))
        assertTrue(lines[2].startsWith("awk '"))
        assertTrue(lines[2].contains("export-98-sockets.txt"))
        assertTrue(lines[2].contains("export-98-sockets.xcl"))
        assertTrue(lines[2].endsWith("|| exit ${'$'}?"))
        // The mount check runs inside the same su script, immediately before
        // tar: the plan-time mountsUnder verdict alone leaves a window for a
        // mount to land before the pack starts, and whatever it holds would
        // be archived.
        val tarLine = lines.indexOfFirst { it.startsWith("tar --exclude=") }
        assertTrue("no tar line in:\n$script", tarLine > 2)
        val guardEnd = lines.indexOfFirst { it.startsWith("done < /proc/mounts") }
        assertTrue("no mounts guard in:\n$script", guardEnd in 3 until tarLine)
        assertEquals("guard must sit immediately before tar", tarLine, guardEnd + 1)
        assertTrue(script.contains("case \"\$mount\" in"))
        assertTrue(script.contains("Mounts remain"))
        // The guard names the rootfs by its escaped canonical path plus the
        // path-tail anchor every /proc/mounts alias spelling shares.
        val rootfsPath = File(filesDir, "environments/98/rootfs").canonicalPath
        assertTrue(script.contains(ChrootLaunch.procMountsEscape(rootfsPath)))
        assertTrue(script.contains("files/environments/98/rootfs"))
        assertEquals(
            "tar --exclude=rootfs/opt/zerotermux/lib -X ${filesDir.path}/export-98-sockets.xcl" +
                " -cf - zerotermux-next.json rootfs/bin rootfs/etc",
            lines[tarLine],
        )
        assertEquals("rc=${'$'}?", lines[tarLine + 1])
        assertEquals("cat ${filesDir.path}/export-98-sockets.txt >&2", lines[tarLine + 2])
        assertEquals("exit ${'$'}rc", lines[tarLine + 3])
        // The same script was actually fed to the process's stdin.
        assertEquals(script, process!!.stdinText())
    }

    @Test
    fun chrootExportReResolvesSuForGrantsThatArriveLate() = runBlocking {
        // RuntimePaths.suPath is read once when the process-wide exporter is built; a
        // KernelSU grant landing afterwards must not leave chroot exports refused until
        // the app restarts. The backend re-resolves suPaths() per launch for the same
        // reason, so the export plan resolves su again instead of trusting the snapshot.
        val envDir = File(filesDir, "environments/98")
        File(envDir, "rootfs/etc").mkdirs()
        var spec: LaunchSpec? = null
        val exporter = exporter(
            launch = { s -> spec = s; FakeProcess(byteArrayOf(1, 2, 3), eof = true) },
            paths = paths(suPath = null),
            suPathResolver = { "/system/bin/su" },
        )
        val ok = exporter.export(
            environment(98L).copy(runtime = RuntimeKind.Chroot), "Alpine",
            { FileOutputStream(File(filesDir, "late-grant.tar.zst")) },
            { true },
        )
        assertTrue("export state: ${exporter.states.value}", ok)
        assertEquals("/system/bin/su", spec!!.executable)
    }

    @Test
    fun chrootExportRefusesWhenFreshSuResolveFindsNothing() = runBlocking {
        // The reverse of a late grant: su revoked after startup must refuse the export
        // rather than launch the stale path the snapshot still names.
        val envDir = File(filesDir, "environments/98")
        File(envDir, "rootfs/etc").mkdirs()
        var launches = 0
        val exporter = exporter(
            launch = {
                launches++
                FakeProcess(byteArrayOf(1, 2, 3), eof = true)
            },
            paths = paths(suPath = "/system/bin/su"),
            suPathResolver = { null },
        )
        var deletes = 0
        val ok = exporter.export(
            environment(98L).copy(runtime = RuntimeKind.Chroot), "Alpine",
            { FileOutputStream(File(filesDir, "revoked.tar.zst")) },
            { deletes++; true },
        )
        assertFalse(ok)
        assertEquals(0, launches)
        assertEquals(1, deletes)
        val state = exporter.states.value[98L]
        assertTrue(state is ExportJob.Failed && state.reason == ExportJob.Reason.Unsupported)
    }

    @Test
    fun chrootExportWithoutTopEntriesStillExcludesSockets() = runBlocking {
        // A rootfs holding only pseudo tops packs just the manifest; find must not run
        // with zero roots (it would scan envDir itself), so the raw list starts empty.
        val envDir = File(filesDir, "environments/98")
        File(envDir, "rootfs").mkdirs()
        var spec: LaunchSpec? = null
        val exporter = exporter(
            launch = { s -> spec = s; FakeProcess(byteArrayOf(1, 2, 3), eof = true) },
            paths = paths(suPath = "/system/bin/su"),
        )
        val ok = exporter.export(
            environment(98L).copy(runtime = RuntimeKind.Chroot), "Alpine",
            { FileOutputStream(File(filesDir, "chroot-empty.tar.xz")) },
            { true },
        )
        assertTrue("export state: ${exporter.states.value}", ok)
        val lines = spec!!.stdinScript!!.lines()
        assertEquals(": > ${filesDir.path}/export-98-sockets.txt", lines[1])
        assertTrue(lines.any { it.startsWith("tar --exclude=") && it.contains(" -X ") })
        assertTrue(lines.any { it.startsWith("tar ") && it.endsWith("zerotermux-next.json") })
    }

    @Test
    fun chrootExportScriptEscapesSocketPathsForTarExclude() {
        // tar -X reads fnmatch patterns: a socket named "a*b" would otherwise exclude
        // every file the glob matches. The awk stage must backslash-escape metacharacters.
        val script = chrootExportScript(
            envDir = File("/data/data/dev.zerotermux/files/environments/7"),
            tops = listOf("bin"),
            members = listOf("zerotermux-next.json", "rootfs/bin"),
            guestLibExclude = "rootfs/opt/zerotermux/lib",
            socketsRaw = File("/data/data/dev.zerotermux/files/export-7-sockets.txt"),
            socketsXcl = File("/data/data/dev.zerotermux/files/export-7-sockets.xcl"),
            rootfs = File("/data/data/dev.zerotermux/files/environments/7/rootfs"),
        )
        val awkLine = script.lines().first { it.startsWith("awk '") }
        // The program escapes * ? [ ] and backslash by prepending a backslash to each.
        assertTrue(awkLine.contains("c==\"*\""))
        assertTrue(awkLine.contains("c==\"?\""))
        assertTrue(awkLine.contains("c==\"[\""))
        assertTrue(awkLine.contains("c==\"]\""))
        assertTrue(awkLine.contains("c==\"\\\\\""))
    }

    @Test
    fun termuxExportPacksFromTheBoundFilesDir() = runBlocking {
        termuxEnv()
        var spec: LaunchSpec? = null
        val recording = exporter(
            launch = { s -> spec = s; FakeProcess(byteArrayOf(1, 2, 3), eof = true) },
        )
        val ok = recording.export(
            termuxEnvironment(), "Termux",
            { FileOutputStream(File(filesDir, "termux.tar.zst")) },
            { true },
        )
        assertTrue("export state: ${recording.states.value}", ok)
        val argv = spec!!.arguments
        val program = "/data/data/com.termux/files/usr/bin/tar"
        val tarArgs = argv.drop(argv.indexOf(program) + 1)
        // tar -C must land inside a bound directory: the guest "/" is not listable
        // under the Termux bind layout, which is what used to fail every export.
        assertFalse(tarArgs.windowed(2).any { it[0] == "-C" && it[1] == "/" })
        val cIndex = tarArgs.indexOf("-C")
        assertEquals("/data/data/com.termux/files", tarArgs[cIndex + 1])
        assertEquals(
            listOf("usr", "home", "xinhao_system.infoJson"),
            tarArgs.drop(cIndex + 2),
        )
        // --transform restores the original backup layout's member prefix.
        assertTrue(tarArgs.contains("s,^usr,data/data/com.termux/files/usr,"))
        assertTrue(tarArgs.contains("s,^home,data/data/com.termux/files/home,"))
        assertTrue(tarArgs.contains("s,^xinhao_system.infoJson,data/data/com.termux/files/xinhao_system.infoJson,"))
        // The bound helper library mountpoint is excluded from the archive.
        assertTrue(tarArgs.contains("--exclude=usr/opt/zerotermux/lib"))
        // envDir is bound at the com.termux files dir so the -C target resolves.
        val binds = argv.windowed(2).filter { it[0] == "-b" }.map { it[1] }
        assertTrue(
            binds.contains(
                "${File(filesDir, "environments/98").path}:/data/data/com.termux/files",
            ),
        )
    }

    @Test
    fun termuxExportIsAGzipTarLikeTheOriginalsAndLeavesNoScratchBehind() = runBlocking {
        termuxEnv()
        val tar = tarBytes(listOf("data/data/com.termux/files/usr/bin/x" to byteArrayOf(1)))
        val recording = exporter(launch = { FakeProcess(tar, eof = true) })
        val target = File(filesDir, "termux.tar.gz")
        val ok = recording.export(termuxEnvironment(), "Termux", { FileOutputStream(target) }, { true })
        assertTrue("export state: ${recording.states.value}", ok)
        // gzip, not zstd: the original app restores only tar.gz, tar.bz2 and tar.xz.
        val magic = target.readBytes().take(2).map { it.toInt() and 0xFF }
        assertEquals(listOf(0x1F, 0x8B), magic)
        assertEquals(tar.toList(), java.util.zip.GZIPInputStream(target.inputStream()).readBytes().toList())
        assertFalse(File(filesDir, "environments/98/xinhao_system.infoJson").exists())
        assertFalse(File(filesDir, "environments/98/zerotermux-next.json").exists())
    }

    @Test
    fun termuxInfoFileIsWrittenLikeGsonWritesTheOriginalsBean() {
        // 2026-05-30 12:43:07 in the zone the formatter uses.
        val created = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.ROOT)
            .parse("2026-05-30 12:43:07")!!.time
        assertEquals(
            """{"systemName":"Old \u0027Phone\u0027 \"x\"","dir":"/data/data/com.termux/files","time":"2026-05-30 12:43:07"}""",
            termuxInfoJson("Old 'Phone' \"x\"", created),
        )
    }

    @Test
    fun distroExportExcludesZtLibMountpoint() = runBlocking {
        rootfsEnv()
        for (runtime in listOf(RuntimeKind.PRoot, RuntimeKind.ChrootNg)) {
            var spec: LaunchSpec? = null
            val recording = exporter(
                launch = { s -> spec = s; FakeProcess(byteArrayOf(1, 2, 3), eof = true) },
            )
            val ok = recording.export(
                environment().copy(runtime = runtime), "Alpine",
                { FileOutputStream(File(filesDir, "distro-${runtime.name}.tar.zst")) },
                { true },
            )
            assertTrue("export state for $runtime: ${recording.states.value}", ok)
            val argv = spec!!.arguments
            assertTrue(
                "missing --exclude=rootfs/opt/zerotermux/lib in $argv",
                argv.contains("--exclude=rootfs/opt/zerotermux/lib"),
            )
        }
    }

    @Test
    fun chrootExportExcludesRuriUmountedMarker() = runBlocking {
        // `ruri -U` drops .ruri_umounted at the rootfs top level; it marks runtime
        // state, not rootfs content, and must not be packed into the backup.
        val rootfs = File(filesDir, "environments/98/rootfs")
        File(rootfs, "etc").mkdirs()
        File(rootfs, ".ruri_umounted").writeText("")
        var spec: LaunchSpec? = null
        val exporter = exporter(
            launch = { s -> spec = s; FakeProcess(byteArrayOf(1, 2, 3), eof = true) },
            paths = paths(suPath = "/system/bin/su"),
        )
        val ok = exporter.export(
            environment(98L).copy(runtime = RuntimeKind.Chroot), "Alpine",
            { FileOutputStream(File(filesDir, "chroot-umounted.tar.xz")) },
            { true },
        )
        assertTrue("export state: ${exporter.states.value}", ok)
        val script = spec!!.stdinScript!!
        assertFalse(script.contains(".ruri_umounted"))
        assertTrue(script.contains("rootfs/etc"))
    }

    @Test
    fun exportHoldsTheSessionGateForEveryRuntime() = runBlocking {
        // Every exportable runtime packs through an engine a session would share:
        // a launch mid-pack writes into the tree tar is reading — a PRoot session's
        // first launch even creates <rootfs>/.l2s — so the gate must hold for the
        // whole run, not only for chroot whose mounts made the hazard obvious first.
        rootfsEnv()
        termuxEnv()
        for (runtime in listOf(RuntimeKind.PRoot, RuntimeKind.ChrootNg, RuntimeKind.Chroot)) {
            var gateDuringLaunch = false
            val recording = exporter(
                launch = {
                    gateDuringLaunch = ExportGate.exporting(99L)
                    FakeProcess(byteArrayOf(1, 2, 3), eof = true)
                },
                paths = paths(suPath = if (runtime == RuntimeKind.Chroot) "/system/bin/su" else null),
            )
            val ok = recording.export(
                environment(99L).copy(runtime = runtime), "Alpine",
                { FileOutputStream(File(filesDir, "gate-$runtime.tar.zst")) },
                { true },
            )
            assertTrue("export state for $runtime: ${recording.states.value}", ok)
            assertTrue("export gate during launch for $runtime", gateDuringLaunch)
            assertFalse("export gate after export for $runtime", ExportGate.exporting(99L))
        }
        var termuxGateDuringLaunch = false
        val termux = exporter(
            launch = {
                termuxGateDuringLaunch = ExportGate.exporting(98L)
                FakeProcess(byteArrayOf(1, 2, 3), eof = true)
            },
        )
        val ok = termux.export(
            termuxEnvironment(), "Termux",
            { FileOutputStream(File(filesDir, "gate-termux.tar.zst")) },
            { true },
        )
        assertTrue("export state: ${termux.states.value}", ok)
        assertTrue("export gate during launch for Termux", termuxGateDuringLaunch)
        assertFalse("export gate after export for Termux", ExportGate.exporting(98L))
    }

    @Test
    fun concurrentExportOfTheSameEnvironmentIsRefused() = runBlocking {
        // The "already exporting" check and the job registration must be one atomic
        // step: a second export arriving while the first is still planning — the
        // chroot-ng capability probe suspends there — used to slip through and pack
        // the same rootfs twice, and let the first finisher drop the session gate
        // while the second was still reading it.
        rootfsEnv()
        val planEntered = CompletableDeferred<Unit>()
        val releasePlan = CompletableDeferred<Unit>()
        var launches = 0
        val exporter = exporter(
            chrootNgPackable = {
                planEntered.complete(Unit)
                releasePlan.await()
                false
            },
            launch = {
                launches++
                FakeProcess(byteArrayOf(1, 2, 3), eof = true)
            },
        )
        var deletes = 0
        val first = async {
            exporter.export(
                environment(), "Alpine",
                { FileOutputStream(File(filesDir, "first.tar.zst")) },
                { true },
            )
        }
        withTimeout(10_000) { planEntered.await() }
        val second = async {
            exporter.export(
                environment(), "Alpine",
                { FileOutputStream(File(filesDir, "second.tar.zst")) },
                { deletes++; true },
            )
        }
        // The second call either completes refused or counts itself active right
        // after passing the already-exporting check; waiting for either keeps the
        // first export blocked inside its plan so the check-then-register gap is
        // certain in both outcomes.
        withTimeout(10_000) {
            while (!second.isCompleted && exporter.activeJobs.value < 2) {
                kotlinx.coroutines.delay(5)
            }
        }
        releasePlan.complete(Unit)
        assertTrue(withTimeout(10_000) { first.await() })
        assertFalse("second export must be refused", withTimeout(10_000) { second.await() })
        assertEquals(1, deletes)
        assertEquals("one packer per environment", 1, launches)
    }

    @Test
    fun prootDistroExportPacksThroughChrootNgWhenSupported() = runBlocking {
        // A PRoot environment's .l2s on-disk format is what chroot-ng -l reads, so the
        // packer can run the faster engine; without device support it stays on PRoot.
        rootfsEnv()
        for ((supported, engine) in listOf(true to "libchrootng.so", false to "libproot.so")) {
            var spec: LaunchSpec? = null
            val recording = exporter(
                launch = { s -> spec = s; FakeProcess(byteArrayOf(1, 2, 3), eof = true) },
                chrootNgPackable = { supported },
            )
            val ok = recording.export(
                environment(), "Alpine",
                { FileOutputStream(File(filesDir, "pack-$supported.tar.zst")) },
                { true },
            )
            assertTrue("export state for supported=$supported: ${recording.states.value}", ok)
            assertTrue(
                "supported=$supported spec=${spec!!.executable}",
                spec!!.executable.endsWith(engine),
            )
        }
    }

    @Test
    fun termuxExportExcludesZtLibMountpoint() = runBlocking {
        termuxEnv()
        // A 000 placeholder directory left by PRoot must not block or appear in the export command.
        val placeholder = File(filesDir, "environments/98/usr/opt/zerotermux/lib")
        placeholder.mkdirs()
        var spec: LaunchSpec? = null
        val recording = exporter(
            launch = { s -> spec = s; FakeProcess(byteArrayOf(1, 2, 3), eof = true) },
        )
        val ok = recording.export(
            termuxEnvironment(), "Termux",
            { FileOutputStream(File(filesDir, "termux-exclude.tar.zst")) },
            { true },
        )
        assertTrue("export state: ${recording.states.value}", ok)
        assertTrue(spec!!.arguments.contains("--exclude=usr/opt/zerotermux/lib"))
    }

    @Test
    fun tarNonZeroExitReportsPackFailureWithSanitizedStderr() = runBlocking {
        rootfsEnv()
        val stderr = "tar: /data/user/0/dev.zerotermux/files/environments/99/rootfs/foo: Cannot open: Permission denied\n" +
            "tar: Exiting with failure status due to previous errors\n"
        val exporter = exporter { FakeProcess(byteArrayOf(1, 2, 3), eof = true, exitCode = 2, stderrText = stderr) }
        var deletes = 0
        val ok = exporter.export(
            environment(), "Alpine",
            { FileOutputStream(File(filesDir, "pack-fail.tar.zst")) },
            { deletes++; true },
        )
        assertFalse(ok)
        assertEquals(1, deletes)
        val state = exporter.states.value[99L] as ExportJob.Failed
        assertEquals(ExportJob.Reason.Pack, state.reason)
        assertEquals(2, state.exitCode)
        val detail = state.detail!!
        assertFalse(detail.contains("/data/user/0"))
        assertTrue(detail.contains("<path>"))
        assertTrue(detail.contains("Cannot open: Permission denied"))
    }

    @Test
    fun destinationWriteFailureReportsIoFailure() = runBlocking {
        rootfsEnv()
        val exporter = exporter { FakeProcess(ByteArray(1024) { 1 }, eof = true) }
        val failingOut = object : java.io.OutputStream() {
            override fun write(b: Int) {
                throw java.io.IOException("ENOSPC")
            }
            override fun write(b: ByteArray, off: Int, len: Int) {
                throw java.io.IOException("ENOSPC")
            }
        }
        var deletes = 0
        val ok = exporter.export(
            environment(), "Alpine",
            { failingOut },
            { deletes++; true },
        )
        assertFalse(ok)
        assertEquals(1, deletes)
        val state = exporter.states.value[99L] as ExportJob.Failed
        assertEquals(ExportJob.Reason.Io, state.reason)
    }

    // ---- canExport: the pre-flight a caller runs before creating a document --------

    @Test
    fun canExportRefusesWhatCannotBePacked() = runBlocking {
        val exporter = exporter { error("must not launch") }
        // No rootfs on disk, and runtimes with no in-guest tar to pack with.
        assertFalse(exporter.canExport(environment(), "Alpine"))
        assertFalse(
            exporter.canExport(environment().copy(runtime = RuntimeKind.Avf), "Avf"),
        )
        termuxEnv()
        assertTrue(exporter.canExport(termuxEnvironment(), "Termux"))
    }

    @Test
    fun canExportLeavesNoManifestBehind() = runBlocking {
        // Chroot without su is refused only after distroPlan wrote the manifest scratch
        // file; the pre-flight must not leave it in the environment directory.
        val envDir = File(filesDir, "environments/98")
        File(envDir, "rootfs/etc").mkdirs()
        val exporter = exporter(paths = paths(suPath = null)) { error("must not launch") }
        assertFalse(
            exporter.canExport(environment(98L).copy(runtime = RuntimeKind.Chroot), "Alpine"),
        )
        assertFalse(File(envDir, "zerotermux-next.json").exists())
    }

    @Test
    fun canExportCleansItsScratch() = runBlocking {
        rootfsEnv()
        val exporter = exporter { error("must not launch") }
        assertTrue(exporter.canExport(environment(), "Alpine"))
        assertFalse(File(filesDir, "environments/99/zerotermux-next.json").exists())
        assertFalse(File(filesDir, "environments/99/rootfs/ztpkg").exists())
    }
}
