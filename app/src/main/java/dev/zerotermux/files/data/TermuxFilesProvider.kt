package dev.zerotermux.files.data

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException

/** The properties files outside apps may read but never change, as the official provider keeps them. */
private val PROTECTED_PROPERTIES = setOf(
    ".termux/termux.properties",
    ".config/termux/termux.properties",
    ".termux/termux.float.properties",
    ".config/termux/termux.float.properties",
)

/**
 * The files `termux-open` shares: `content://<package>.files/<path in the Termux environment>`.
 * The official provider's behavior carries over: the path must be inside the environment's files or
 * phone storage after links are followed, `allow-external-apps` must be true, and the properties
 * files open read-only. The provider requires the RUN_COMMAND permission, so a plain app cannot
 * reach it, while an app that `termux-open` shares a file with is granted just that URI.
 */
internal class TermuxFilesProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<String>?,
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String?,
    ): Cursor {
        val path = uri.path.orEmpty()
        val file = File(path)
        // The row reports the path's own name and, when it resolves, the real size, as an app asks
        // before it opens the stream.
        val size = TermuxFileAccess.default(requireNotNull(context))?.hostFile(path)?.length() ?: 0L
        val columns = projection ?: arrayOf(
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns._ID,
        )
        val row = Array<Any?>(columns.size) { index ->
            when (columns[index]) {
                MediaStore.MediaColumns.DISPLAY_NAME -> file.name
                MediaStore.MediaColumns.SIZE -> size
                MediaStore.MediaColumns._ID -> 1
                else -> null
            }
        }
        return MatrixCursor(columns).apply { addRow(row) }
    }

    override fun getType(uri: Uri): String? {
        val name = uri.lastPathSegment?.takeIf { it.isNotEmpty() } ?: return null
        val dot = name.lastIndexOf('.')
        if (dot < 0) return null
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substring(dot + 1).lowercase())
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int = 0

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?): Int = 0

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val access = TermuxFileAccess.default(requireNotNull(context))
            ?: throw FileNotFoundException("No Termux environment is installed")
        val path = uri.path ?: throw IllegalArgumentException("Invalid path: $uri")
        val file = access.hostFile(path) ?: throw FileNotFoundException("Invalid path: $path")
        if (!access.externalAppsAllowed()) {
            throw IllegalArgumentException(
                "$LOG_TAG requires allow-external-apps=true in ~/.termux/termux.properties",
            )
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(effectiveMode(access.home, file, mode)))
    }

    private companion object {
        const val LOG_TAG = "TermuxFilesProvider"
    }
}

/** [requested] unless [file] is one of the properties files, which only open for reading. */
internal fun effectiveMode(home: File, file: File, requested: String): String {
    val readOnly = PROTECTED_PROPERTIES.any { File(home, it).canonicalPath == file.canonicalPath }
    return if (readOnly) "r" else requested
}
