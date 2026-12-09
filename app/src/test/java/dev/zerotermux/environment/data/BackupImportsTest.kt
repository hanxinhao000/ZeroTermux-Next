package dev.zerotermux.environment.data

import dev.zerotermux.environment.UnpackFailure
import dev.zerotermux.download.DownloadResult
import dev.zerotermux.download.NetworkState
import dev.zerotermux.environment.RootfsInstall
import dev.zerotermux.environment.RootfsSource
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The Termux half of a backup import: the picked copy is claimed for the job's whole run —
 * success, failure or cancel all release it — while a distro install's claim on the same
 * file keeps it alive past this job's end.
 */
class BackupImportsTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var filesDir: File

    @Before
    fun setUp() {
        filesDir = temporaryFolder.newFolder("files")
    }

    private fun imports(
        unpack: suspend (File, File, File, RootfsSource, File?, (Long) -> Unit) -> RootfsUnpack.Result,
    ): BackupImports {
        val termux = TermuxInstaller(
            filesDir = filesDir,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            release = { null },
            abi = "aarch64",
            networkState = MutableStateFlow(NetworkState(available = true, networkId = "test")),
            fetch = { _, _, _ -> DownloadResult.IoError("imports never fetch") },
            secondStage = { true },
        )
        return BackupImports(
            filesDir = filesDir,
            termux = termux,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            startService = {},
            unpack = unpack,
        )
    }

    /** Unpacks a minimal Termux tree: runImport only accepts staging dirs holding usr and home. */
    private val goodUnpack: suspend (File, File, File, RootfsSource, File?, (Long) -> Unit) -> RootfsUnpack.Result =
        { _, staging, _, _, _, _ ->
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
        val imports = imports { _, _, _, _, _, _ -> RootfsUnpack.Result.Failure(UnpackFailure.Unsafe) }
        val file = picked()
        imports.importTermux(9, file, "none")
        awaitState(imports, 9) { it is RootfsInstall.Failed }
        awaitGone(file)
    }

    @Test
    fun aCancelledImportDeletesThePickedCopy() = runBlocking {
        val imports = imports { _, _, _, _, _, _ -> awaitCancellation() }
        val file = picked()
        imports.importTermux(9, file, "none")
        imports.cancelAndWait(9)
        awaitGone(file)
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
}
