package dev.zerotermux.environment.data

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import dev.zerotermux.common.writeFileAtomic
import java.io.File

/**
 * Remembers which SAF documents running exports are writing, so the next launch can delete
 * the partial package a killed process leaves behind — the exporter can only remove the
 * document while it is alive to do so. Every tracked document carries a persisted URI
 * grant, which is what lets the sweep still reach it after a restart; providers that do
 * not offer persisted grants simply leave their exports untracked, the same as before.
 * [settle] runs on every finished export: the document is then either complete and must
 * be kept, or already deleted by the export itself. Only a process death between track
 * and settle leaves an entry behind, and [sweep] collects exactly those.
 */
internal object PendingExportDocuments {
    private const val TAG = "PendingExportDocs"
    private const val FILE_NAME = "pending-export-documents"
    private val GRANT_FLAGS =
        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

    private val lock = Any()

    /**
     * Starts tracking [uri] as an export destination. A provider that refuses a persisted
     * grant cannot be swept later, so the document is left untracked rather than recorded
     * without a way to reach it.
     */
    fun track(context: Context, uri: Uri) {
        val resolver = context.contentResolver
        val granted = runCatching {
            resolver.takePersistableUriPermission(uri, GRANT_FLAGS)
        }.isSuccess
        if (!granted) {
            Log.w(TAG, "provider does not persist grants; export document stays untracked")
            return
        }
        if (!record(context.filesDir, uri.toString())) {
            runCatching { resolver.releasePersistableUriPermission(uri, GRANT_FLAGS) }
        }
    }

    /** The export ended: forget [uri] and drop the grant the tracker took on it. */
    fun settle(context: Context, uri: Uri) {
        if (forget(context.filesDir, uri.toString())) {
            runCatching {
                context.contentResolver.releasePersistableUriPermission(uri, GRANT_FLAGS)
            }
        }
    }

    /**
     * Deletes every document a dead export left behind. Entries whose document is already
     * gone — the export deleted it before dying — are dropped too; only documents that
     * still exist and refuse deletion stay recorded for the next launch.
     */
    fun sweep(context: Context) {
        val resolver = context.contentResolver
        sweep(context.filesDir) { uri -> removeDocument(resolver, Uri.parse(uri)) }
    }

    /** Removes [uri]'s document and its persisted grant; false while the document remains. */
    private fun removeDocument(resolver: ContentResolver, uri: Uri): Boolean {
        val deleted = runCatching {
            DocumentsContract.deleteDocument(resolver, uri) != null
        }.getOrDefault(false)
        if (!deleted && documentExists(resolver, uri)) return false
        runCatching { resolver.releasePersistableUriPermission(uri, GRANT_FLAGS) }
        return true
    }

    /** Whether the provider still lists [uri]; a document the export already removed counts as gone. */
    private fun documentExists(resolver: ContentResolver, uri: Uri): Boolean =
        resolver
            .query(uri, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)
            ?.use { it.moveToFirst() } == true

    // ---- the record file --------------------------------------------------------

    /**
     * Deletes every recorded document [remove] confirms gone. The file is re-read under the
     * lock before rewriting so a document tracked while the sweep ran is not lost.
     */
    internal fun sweep(filesDir: File, remove: (String) -> Boolean) {
        val pending = synchronized(lock) { read(filesDir) }
        if (pending.isEmpty()) return
        val handled = pending.filter { uri ->
            runCatching { remove(uri) }.getOrDefault(false)
        }.toSet()
        if (handled.isEmpty()) return
        synchronized(lock) {
            write(filesDir, read(filesDir) - handled)
        }
    }

    /** Adds [uri] to the record; false when the write failed. */
    internal fun record(filesDir: File, uri: String): Boolean =
        runCatching {
            synchronized(lock) {
                write(filesDir, read(filesDir) + uri)
                true
            }
        }.getOrDefault(false)

    /** Drops [uri] from the record; false when it was not tracked. */
    internal fun forget(filesDir: File, uri: String): Boolean =
        runCatching {
            synchronized(lock) {
                val lines = read(filesDir)
                if (uri !in lines) return@synchronized false
                write(filesDir, lines - uri)
                true
            }
        }.getOrDefault(false)

    private fun store(filesDir: File): File = File(filesDir, FILE_NAME)

    internal fun read(filesDir: File): Set<String> =
        runCatching { store(filesDir).readText() }
            .getOrDefault("")
            .lineSequence()
            .filter { it.isNotEmpty() }
            .toSet()

    private fun write(filesDir: File, uris: Set<String>) {
        val file = store(filesDir)
        if (uris.isEmpty()) {
            file.delete()
        } else {
            writeFileAtomic(file, (uris.joinToString("\n") + "\n").toByteArray())
        }
    }
}
