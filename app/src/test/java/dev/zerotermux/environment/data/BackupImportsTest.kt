package dev.zerotermux.environment.data

import dev.zerotermux.download.DownloadResult
import dev.zerotermux.environment.UnpackFailure
import dev.zerotermux.environment.RootfsInstall
import dev.zerotermux.environment.RootfsSource
import java.io.File
import java.io.FileOutputStream
import java.nio.file.FileSystems
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The Termux half of a backup import: the picked copy is claimed for the job's whole run —
 * success, failure or cancel all release it — while a distro install's claim on the same
 * file keeps it alive past this job's end. The restore itself replaces usr/ and home/
 * through the atomic swap, refuses to run over a live session, and leaves residue a
 * killed process's startup recovery settles.
 */
class BackupImportsTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var filesDir: File

    @Before
    fun setUp() {
        filesDir = temporaryFolder.newFolder("files")
    }

    /** The session side of an import, faked: [live] ids refuse the run, [blocked] tracks the gate. */
    private class FakeSessions(vararg live: Long) : ImportSessionGuard {
        private val liveIds = live.toSet()
        val blocked = ConcurrentHashMap.newKeySet<Long>()
        override fun blockEnvironments(ids: Set<Long>) {
            blocked += ids
        }
        override fun unblockEnvironments(ids: Set<Long>) {
            blocked -= ids
        }
        override fun liveEnvironmentIds(): Set<Long> = liveIds
    }

    private fun imports(
        unpack: suspend (File, File, File, RootfsSource, String, File?, (Long) -> Unit) -> RootfsUnpack.Result,
        sessions: ImportSessionGuard = FakeSessions(),
    ): BackupImports {
        val termux = TermuxInstaller(
            filesDir = filesDir,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            release = { null },
            bootstrapPackages = { null },
            fetch = { _, _, _ -> DownloadResult.IoError("unused") },
            networkState = null,
            secondStage = { true },
        )
        return BackupImports(
            filesDir = filesDir,
            termux = termux,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            startService = {},
            sessions = sessions,
            unpack = unpack,
        )
    }

    /** Unpacks a minimal Termux tree: runImport only accepts staging dirs holding usr and home. */
    private val goodUnpack: suspend (File, File, File, RootfsSource, String, File?, (Long) -> Unit) -> RootfsUnpack.Result =
        { _, staging, _, _, _, _, _ ->
            File(staging, "usr").mkdirs()
            File(staging, "home").mkdirs()
            RootfsUnpack.Result.Success(files = 1)
        }

    private fun picked(name: String = "picked-1.tar"): File =
        File(PickedBackups.dir(filesDir), name).apply {
            parentFile?.mkdirs()
            writeText("archive")
        }

    private fun awaitState(imports: BackupImports, id: Long, done: (RootfsInstall) -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            if (done(imports.stateOf(id))) return
            Thread.sleep(10)
        }
        throw AssertionError("import never reached the expected state: ${imports.stateOf(id)}")
    }

    private fun awaitGone(file: File) {
        val deadline = System.currentTimeMillis() + 10_000
        while (file.exists() && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertFalse("the picked copy was not deleted", file.exists())
    }

    /** Waits out a recovery job: every residue path an interrupted import leaves is gone. */
    private fun awaitResidueGone(id: Long) {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            if (!termuxImportAsideDir(filesDir, id).exists() &&
                !termuxImportStagingDir(filesDir, id).exists() &&
                !termuxImportRestoredMarker(filesDir, id).exists()
            ) {
                return
            }
            Thread.sleep(10)
        }
        throw AssertionError("import residue was not cleaned for environment $id")
    }

    private fun writeTree(dir: File, vararg paths: String) {
        paths.forEach { rel ->
            File(dir, rel).apply { parentFile?.mkdirs() }.writeText(rel)
        }
    }

    @Test
    fun aFinishedImportDeletesThePickedCopy() = runBlocking {
        val imports = imports(goodUnpack)
        val file = picked()
        imports.importTermux(9, file, "none")
        awaitState(imports, 9) { it is RootfsInstall.Installed }
        awaitGone(file)
    }

    @Test
    fun aFailedImportStillDeletesThePickedCopy() = runBlocking {
        val imports = imports(unpack = { _, _, _, _, _, _, _ -> RootfsUnpack.Result.Failure(UnpackFailure.Unsafe) })
        val file = picked()
        imports.importTermux(9, file, "none")
        awaitState(imports, 9) { it is RootfsInstall.Failed }
        awaitGone(file)
    }

    @Test
    fun aCancelledImportDeletesThePickedCopy() = runBlocking {
        val imports = imports(unpack = { _, _, _, _, _, _, _ -> awaitCancellation() })
        val file = picked()
        imports.importTermux(9, file, "none")
        imports.cancelAndWait(9)
        awaitGone(file)
    }

    @Test
    fun aUsrOnlyPackageImportsWithAnEmptyHome() = runBlocking {
        // termux-backup archives usr/ alone; the unpacker leaves no home/ behind.
        val usrOnly: suspend (File, File, File, RootfsSource, String, File?, (Long) -> Unit) -> RootfsUnpack.Result =
            { _, staging, _, _, _, _, _ ->
                File(staging, "usr/bin").mkdirs()
                RootfsUnpack.Result.Success(files = 1)
            }
        val imports = imports(usrOnly)
        val file = picked()
        imports.importTermux(9, file, "gz", "")
        awaitState(imports, 9) { it is RootfsInstall.Installed }
        assertTrue(File(termuxPrefixDir(filesDir, 9), "bin").isDirectory)
        assertTrue(termuxHomeDir(filesDir, 9).isDirectory)
        assertEquals(0, termuxHomeDir(filesDir, 9).list()!!.size)
    }

    @Test
    fun theDetectedLayoutPrefixReachesTheUnpacker() = runBlocking {
        val seen = java.util.concurrent.CopyOnWriteArrayList<String?>()
        val recording: suspend (File, File, File, RootfsSource, String, File?, (Long) -> Unit) -> RootfsUnpack.Result =
            { a, s, e, source, g, o, p ->
                seen += source.entryPrefix
                goodUnpack(a, s, e, source, g, o, p)
            }
        val imports = imports(recording)
        imports.importTermux(9, picked("a.tar"), "none")
        awaitState(imports, 9) { it is RootfsInstall.Installed }
        imports.importTermux(10, picked("b.tar"), "gz", "files/")
        awaitState(imports, 10) { it is RootfsInstall.Installed }
        assertEquals(listOf<String?>("data/data/com.termux/files/", "files/"), seen.sortedBy { it!!.length }.reversed())
    }

    @Test
    fun aDistroClaimKeepsTheCopyPastTheImport() = runBlocking {
        val imports = imports(goodUnpack)
        val file = picked()
        // The same backup also feeds a distro install; its claim outlives this job.
        PickedBackups.claimDistro(7, file)
        imports.importTermux(9, file, "none")
        awaitState(imports, 9) { it is RootfsInstall.Installed }
        // importing() clears when the job's completion handler starts; the release is its
        // last step, so give it a beat before checking what survived.
        val deadline = System.currentTimeMillis() + 10_000
        while (imports.importing(9) && System.currentTimeMillis() < deadline) Thread.sleep(10)
        Thread.sleep(100)
        assertTrue("the distro install still reads the copy", file.isFile)
        PickedBackups.releaseDistro(filesDir, 7)
        assertFalse(file.exists())
    }

    // ---- BK-1: no restore over a live session ---------------------------------

    @Test
    fun anImportRefusesWhileASessionIsLive() = runBlocking {
        val imports = imports(goodUnpack, FakeSessions(9))
        val file = picked()
        imports.importTermux(9, file, "none")
        awaitState(imports, 9) { it is RootfsInstall.Failed }
        // The refusal happens before a byte is unpacked: the live prefix stays untouched.
        assertFalse(termuxPrefixDir(filesDir, 9).exists())
        assertFalse(termuxImportStagingDir(filesDir, 9).exists())
        awaitGone(file)
    }

    @Test
    fun anImportBlocksNewSessionsForItsWholeRun() = runBlocking {
        val sessions = FakeSessions()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val imports = imports(
            unpack = { _, staging, _, _, _, _, _ ->
                File(staging, "usr").mkdirs()
                File(staging, "home").mkdirs()
                started.countDown()
                release.await(10, TimeUnit.SECONDS)
                RootfsUnpack.Result.Success(files = 1)
            },
            sessions = sessions,
        )
        val file = picked()
        imports.importTermux(9, file, "none")
        assertTrue("the unpack never started", started.await(10, TimeUnit.SECONDS))
        // While the files are being replaced no new shell may spawn for the environment.
        assertTrue(9L in sessions.blocked)
        release.countDown()
        awaitState(imports, 9) { it is RootfsInstall.Installed }
        val deadline = System.currentTimeMillis() + 10_000
        while (9L in sessions.blocked && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertFalse("the session block outlived the import", 9L in sessions.blocked)
        awaitGone(file)
    }

    // ---- BK-2: the prefix swap is atomic --------------------------------------

    @Test
    fun aSuccessfulImportSwapsPrefixAndHomeAsOneSet() = runBlocking {
        writeTree(termuxPrefixDir(filesDir, 9), "bin/old-tool")
        writeTree(termuxHomeDir(filesDir, 9), "old-doc")
        val unpack = { _: File, staging: File, _: File, _: RootfsSource, _: String, _: File?, _: (Long) -> Unit ->
            writeTree(File(staging, "usr"), "bin/new-tool")
            writeTree(File(staging, "home"), "new-doc")
            RootfsUnpack.Result.Success(files = 2)
        }
        val imports = imports(unpack)
        val file = picked()
        imports.importTermux(9, file, "none")
        awaitState(imports, 9) { it is RootfsInstall.Installed }
        val prefix = termuxPrefixDir(filesDir, 9)
        val home = termuxHomeDir(filesDir, 9)
        assertEquals("bin/new-tool", File(prefix, "bin/new-tool").readText())
        assertFalse("the old prefix survived the swap", File(prefix, "bin/old-tool").exists())
        assertEquals("new-doc", File(home, "new-doc").readText())
        assertFalse("the old home survived the swap", File(home, "old-doc").exists())
        assertFalse("swap residue left behind", termuxImportAsideDir(filesDir, 9).exists())
        assertFalse(termuxImportStagingDir(filesDir, 9).exists())
        awaitGone(file)
    }

    @Test
    fun homeIsReplacedEvenWhenNoPrefixExisted() = runBlocking {
        // The old code only cleaned home/ when usr/ existed, so a stale home survived.
        writeTree(termuxHomeDir(filesDir, 9), "stale-doc")
        val imports = imports(goodUnpack)
        val file = picked()
        imports.importTermux(9, file, "none")
        awaitState(imports, 9) { it is RootfsInstall.Installed }
        assertFalse(
            "home/ kept files from before the import",
            File(termuxHomeDir(filesDir, 9), "stale-doc").exists(),
        )
        assertTrue(termuxPrefixDir(filesDir, 9).isDirectory)
    }

    // ---- BK-2: startup recovery of an interrupted swap ------------------------

    @Test
    fun anInterruptedSwapRestoresTheOldTrees() = runBlocking {
        val id = 9L
        // Kill after the swap but before the restore was recorded: the old trees sit in
        // .termux-old, the new ones already at usr/ and home/, staging still present.
        // aside/usr and aside/home are the displaced trees themselves.
        writeTree(File(termuxImportAsideDir(filesDir, id), "usr"), "bin/old-tool")
        writeTree(File(termuxImportAsideDir(filesDir, id), "home"), "old-doc")
        writeTree(termuxPrefixDir(filesDir, id), "bin/new-tool")
        writeTree(termuxHomeDir(filesDir, id), "new-doc")
        writeTree(termuxImportStagingDir(filesDir, id), "leftover")
        val imports = imports(goodUnpack)
        imports.resumeInterrupted()
        awaitResidueGone(id)
        val prefix = termuxPrefixDir(filesDir, id)
        val home = termuxHomeDir(filesDir, id)
        assertEquals("bin/old-tool", File(prefix, "bin/old-tool").readText())
        assertFalse("the placed new prefix survived recovery", File(prefix, "bin/new-tool").exists())
        assertEquals("old-doc", File(home, "old-doc").readText())
        assertFalse(File(home, "new-doc").exists())
    }

    @Test
    fun aRecordedSwapOnlyLeavesResidueCleanup() = runBlocking {
        val id = 9L
        // The restore was recorded before the kill: the new trees are the intended
        // state, so recovery removes residue without rolling anything back.
        termuxImportRestoredMarker(filesDir, id)
            .apply { parentFile?.mkdirs() }.writeText("")
        writeTree(termuxImportAsideDir(filesDir, id), "usr/bin/old-tool", "home/old-doc")
        writeTree(termuxPrefixDir(filesDir, id), "bin/new-tool")
        writeTree(termuxHomeDir(filesDir, id), "new-doc")
        writeTree(termuxImportStagingDir(filesDir, id), "leftover")
        val imports = imports(goodUnpack)
        imports.resumeInterrupted()
        awaitResidueGone(id)
        assertEquals(
            "bin/new-tool",
            File(termuxPrefixDir(filesDir, id), "bin/new-tool").readText(),
        )
        assertEquals(
            "new-doc",
            File(termuxHomeDir(filesDir, id), "new-doc").readText(),
        )
    }

    @Test
    fun aCompletedSwapFinishesRecordingInsteadOfRollingBack() = runBlocking {
        val id = 9L
        // The set landed and .swap-done was written, but the kill hit before the
        // restore marker: recovery must keep the new trees and only finish the
        // bookkeeping, not roll the finished swap back to the old trees.
        writeTree(termuxImportAsideDir(filesDir, id), "usr/bin/old-tool", "home/old-doc")
        File(termuxImportAsideDir(filesDir, id), ".swap-done").writeText("")
        writeTree(termuxPrefixDir(filesDir, id), "bin/new-tool")
        writeTree(termuxHomeDir(filesDir, id), "new-doc")
        writeTree(termuxImportStagingDir(filesDir, id), "leftover")
        val imports = imports(goodUnpack)
        imports.resumeInterrupted()
        awaitResidueGone(id)
        assertEquals(
            "bin/new-tool",
            File(termuxPrefixDir(filesDir, id), "bin/new-tool").readText(),
        )
        assertEquals(
            "new-doc",
            File(termuxHomeDir(filesDir, id), "new-doc").readText(),
        )
        assertFalse(File(termuxPrefixDir(filesDir, id), "bin/old-tool").exists())
    }

    @Test
    fun aPlacedNewTreeWithoutAnOldOneIsDropped() = runBlocking {
        val id = 9L
        // A fresh environment's swap died mid-set: usr/ already holds the placed new
        // tree but its staging source is gone, while home/'s source survives — proof
        // the set never completed. The pre-import state had nothing at usr/, so the
        // placed tree must go, not stay half-installed.
        termuxImportAsideDir(filesDir, id).mkdirs()
        writeTree(termuxPrefixDir(filesDir, id), "bin/new-tool")
        writeTree(termuxImportStagingDir(filesDir, id), "home/new-doc")
        val imports = imports(goodUnpack)
        imports.resumeInterrupted()
        awaitResidueGone(id)
        // Recovery ends by re-verifying through install(), which legitimately creates
        // home/ for the bootstrap — the assertion is on the dropped content, not the dir.
        assertFalse(
            "the placed new prefix survived an interrupted swap",
            File(termuxPrefixDir(filesDir, id), "bin/new-tool").exists(),
        )
        assertFalse(File(termuxHomeDir(filesDir, id), "new-doc").exists())
    }

    @Test
    fun partialStagingIsDroppedAtStartup() = runBlocking {
        val id = 9L
        // Kill during the unpack: only .termux-import exists, nothing was ever placed.
        writeTree(termuxImportStagingDir(filesDir, id), "usr/bin/tool", "home/doc")
        val imports = imports(goodUnpack)
        imports.resumeInterrupted()
        awaitResidueGone(id)
        assertFalse(File(termuxPrefixDir(filesDir, id), "bin/tool").exists())
        assertFalse(File(termuxHomeDir(filesDir, id), "doc").exists())
    }

    // ---- BK-3: absolute links inside the backup resolve into the tree -----------

    private fun termuxBackupArchive(): File {
        val prefix = "data/data/com.termux/files/"
        val file = File(PickedBackups.dir(filesDir), "backup.tar").apply {
            parentFile?.mkdirs()
        }
        FileOutputStream(file).use { raw ->
            TarArchiveOutputStream(raw).use { tar ->
                fun entry(name: String, dir: Boolean = false, link: String? = null, body: String? = null) {
                    val e = when {
                        dir -> TarArchiveEntry("$prefix$name", TarConstants.LF_DIR)
                        link != null -> TarArchiveEntry("$prefix$name", TarConstants.LF_SYMLINK)
                            .apply { linkName = link }
                        else -> TarArchiveEntry("$prefix$name").apply {
                            size = body!!.toByteArray().size.toLong()
                        }
                    }
                    tar.putArchiveEntry(e)
                    body?.let { tar.write(it.toByteArray()) }
                    tar.closeArchiveEntry()
                }
                entry("usr/", dir = true)
                entry("usr/bin/", dir = true)
                entry("usr/bin/nano", body = "nano\n")
                // Termux spells in-prefix links absolute; they must land inside the tree.
                entry("usr/bin/editor", link = "/data/data/com.termux/files/usr/bin/nano")
                // A host path outside the files prefix stays verbatim.
                entry("usr/bin/sh", link = "/system/bin/sh")
                entry("home/", dir = true)
                entry("home/doc", body = "doc\n")
            }
        }
        return file
    }

    @Test
    fun absoluteBackupLinksResolveIntoTheRestoredTree() = runBlocking {
        assumeTrue(
            "POSIX file attributes are required for symlinks",
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
        )
        val realUnpack: suspend (File, File, File, RootfsSource, String, File?, (Long) -> Unit) -> RootfsUnpack.Result =
            { archive, staging, finalRoot, source, guestRoot, ownershipFile, onBytes ->
                RootfsUnpack.unpack(
                    archive, staging, finalRoot, source,
                    ownershipFile = ownershipFile,
                    onBytes = onBytes,
                    guestRoot = guestRoot,
                )
            }
        val imports = imports(realUnpack)
        val file = termuxBackupArchive()
        imports.importTermux(9, file, "none")
        awaitState(imports, 9) { it is RootfsInstall.Installed }
        val bin = termuxPrefixDir(filesDir, 9).resolve("bin")
        // The in-prefix absolute target was re-anchored into the tree: the stored text is
        // relative and the link resolves to nano inside the restored prefix.
        val stored = Files.readSymbolicLink(bin.resolve("editor").toPath()).toString()
        assertFalse("editor kept an absolute guest path: $stored", stored.startsWith("/"))
        assertTrue("editor does not resolve inside the prefix", Files.exists(bin.resolve("editor").toPath()))
        // The out-of-prefix host path is stored verbatim, not re-anchored into the tree.
        assertEquals("/system/bin/sh", Files.readSymbolicLink(bin.resolve("sh").toPath()).toString())
        assertEquals("doc\n", File(termuxHomeDir(filesDir, 9), "doc").readText())
        awaitGone(file)
    }
}
