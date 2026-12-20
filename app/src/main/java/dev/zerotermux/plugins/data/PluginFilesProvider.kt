package dev.zerotermux.plugins.data

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import dev.zerotermux.environment.data.defaultTermuxEnvironmentDir
import dev.zerotermux.plugins.TermuxScriptDirectory
import java.io.FileNotFoundException

/**
 * Read-only listing of the default Termux environment's script directories for the plugins that
 * run them (Widget, Tasker, Boot). `content://<app id>.pluginfiles/<directory key>` lists the
 * directory; `…/<directory key>/<name>` opens one file. Only senders holding the signature
 * permission `dev.zerotermux.permission.PLUGIN_FILES` reach it, so no other app can read a
 * script of the environment through it.
 */
internal class PluginFilesProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? {
        if (uri.pathSegments.size != 1) return null
        val cursor = MatrixCursor(COLUMNS)
        val directory = TermuxScriptDirectory.byKey(uri.pathSegments[0]) ?: return cursor
        val environment = defaultTermuxEnvironmentDir(checkNotNull(context)) ?: return cursor
        listTermuxScripts(environment, directory).forEach { file ->
            cursor.addRow(arrayOf<Any>(file.name, file.size))
        }
        return cursor
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val segments = uri.pathSegments
        val directory = TermuxScriptDirectory.byKey(segments.getOrNull(0))
        val name = segments.getOrNull(1)
        if (segments.size != 2 || directory == null || name == null || mode != "r") {
            throw FileNotFoundException(uri.toString())
        }
        val environment = defaultTermuxEnvironmentDir(checkNotNull(context))
            ?: throw FileNotFoundException(uri.toString())
        val file = resolveTermuxScript(environment, directory, name)
            ?: throw FileNotFoundException(uri.toString())
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri = throw UnsupportedOperationException(READ_ONLY)

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException(READ_ONLY)

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException(READ_ONLY)

    private companion object {
        const val READ_ONLY = "The plugin files provider is read-only."
        val COLUMNS = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
    }
}
