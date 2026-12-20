package dev.zerotermux.app

import android.content.Context
import android.util.Log
import dev.zerotermux.common.deleteTree
import dev.zerotermux.environment.data.ChrootOwnership
import dev.zerotermux.files.data.ProcessSuCommandRunner
import dev.zerotermux.fullbackup.data.DataSwap
import dev.zerotermux.fullbackup.data.SecretsDocumentException
import dev.zerotermux.fullbackup.data.SwapRoot
import dev.zerotermux.runtime.data.findSuPath
import dev.zerotermux.runtime.data.runtimePaths
import dev.zerotermux.ssh.data.AndroidKeyStoreSealer
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.GeneralSecurityException
import kotlinx.coroutines.runBlocking

/**
 * What a full data package import leaves for the next process, and how that process finishes it.
 * The import writes a verified copy into staging and a journal; the switch itself runs here, at
 * the very start of the next process, before any store, preference file or database is open,
 * because nothing else can replace files a running process has already loaded.
 */
internal object FullBackupStartup {
    private const val TAG = "FullBackupStartup"
    private const val SECRETS_FILE = "secrets.sealed"

    /** The Keystore key that carries the plaintext secrets across the restart, so they are never on disk in the clear. */
    private const val HANDOFF_ALIAS = "dev.zerotermux.fullbackup.handoff"
    private const val SU_DELETE_TIMEOUT_MS = 10 * 60 * 1000L

    /**
     * Runs before anything else in the process. With a journal the verified copy replaces the
     * data and the secrets are sealed again with this device's keys; with none, anything a killed
     * import left behind is deleted and the data was never touched.
     */
    fun run(context: Context) {
        val roots = roots(context)
        val control = roots[0].control
        val swap = DataSwap(roots)
        try {
            if (swap.hasJournal()) {
                val externalReady = roots.size > 1
                swap.run(available = { index -> index == 0 || externalReady })
                rebindSecrets(context, control.resolve(SECRETS_FILE).toFile())
                swap.complete()
            } else {
                Files.deleteIfExists(control.resolve(SECRETS_FILE))
            }
        } catch (e: IOException) {
            // The data stays as the last step left it and the journal stays, so the next start
            // continues; the app still opens rather than failing before anything can report it.
            Log.w(TAG, "the data switch could not finish", e)
            return
        }
        if (!swap.hasJournal()) {
            Thread { clearScratch(context, roots) }.apply { isDaemon = true; name = "full-backup-cleanup" }.start()
        }
    }

    /** Seals [secrets] with the handoff key for the next process; null when the package carried none. */
    fun handoff(context: Context, secrets: ByteArray?, expected: Boolean) {
        val file = roots(context)[0].control.resolve(SECRETS_FILE)
        Files.createDirectories(file.parent)
        if (!expected || secrets == null) {
            Files.deleteIfExists(file)
            return
        }
        Files.write(file, AndroidKeyStoreSealer(HANDOFF_ALIAS).seal(secrets))
    }

    fun discardHandoff(context: Context) {
        Files.deleteIfExists(roots(context)[0].control.resolve(SECRETS_FILE))
    }

    private fun rebindSecrets(context: Context, file: File) {
        if (!file.exists()) return
        val plain = try {
            AndroidKeyStoreSealer(HANDOFF_ALIAS).open(file.readBytes())
        } catch (e: GeneralSecurityException) {
            Log.w(TAG, "the handed-off secrets cannot be opened", e)
            return
        }
        try {
            val result = FullBackupSecrets.rebind(context, plain)
            Log.i(TAG, "secrets sealed again: ${result.rebound} placed, ${result.missing} missing, ${result.changed} changed")
        } catch (e: SecretsDocumentException) {
            Log.w(TAG, "the handed-off secrets are not a secrets document", e)
        } finally {
            plain.fill(0)
        }
        if (!file.delete()) Log.w(TAG, "the handed-off secrets file could not be deleted")
    }

    private fun roots(context: Context): List<SwapRoot> {
        val data = SwapRoot(context.dataDir.toPath(), FullBackupController.DATA_RESERVED)
        val external = context.getExternalFilesDir(null)?.parentFile?.takeIf { it.isDirectory }
            ?.let { SwapRoot(it.toPath(), FullBackupController.EXTERNAL_RESERVED) }
        return listOfNotNull(data, external)
    }

    /** Deletes staging and the replaced data; a root-owned tree plain deletion cannot remove goes to su. */
    fun clearScratch(context: Context, roots: List<SwapRoot>) {
        roots.forEach { root ->
            DataSwap.scratch(root).forEach { dir ->
                deleteTree(dir)
                if (Files.exists(dir, java.nio.file.LinkOption.NOFOLLOW_LINKS)) deleteWithSu(context, dir.toString())
            }
            root.control.toFile().listFiles { f -> f.name.startsWith("su-") }?.forEach { it.delete() }
        }
    }

    private fun deleteWithSu(context: Context, path: String) {
        val paths = runtimePaths(context).copy(suPath = findSuPath())
        val spec = ChrootOwnership.deleteSpec(paths, path)
        if (spec == null) {
            Log.w(TAG, "root-owned leftovers at $path need su to delete")
            return
        }
        val result = runBlocking { ProcessSuCommandRunner.run(spec, SU_DELETE_TIMEOUT_MS) }
        if (result.exitCode != 0) Log.w(TAG, "su could not delete $path: ${result.stderr.take(300)}")
    }
}
