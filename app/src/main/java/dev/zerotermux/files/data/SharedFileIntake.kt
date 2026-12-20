package dev.zerotermux.files.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.OpenableColumns
import androidx.core.content.IntentCompat
import dev.zerotermux.files.ConflictChoice
import dev.zerotermux.files.FileFailure
import dev.zerotermux.files.FileOperationException
import dev.zerotermux.files.SharedFile
import dev.zerotermux.files.SharedFiles
import dev.zerotermux.files.TransferProgress
import dev.zerotermux.files.TransferResult
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val PROGRESS_INTERVAL_MS = 100L
private const val STREAM_BUFFER_BYTES = 16 * 1024

internal data class RawSharedStream(
    val uri: String,
    val scheme: String?,
    val filePath: String?,
    val lastPathSegment: String?,
)

internal data class QueriedStreamMeta(
    val displayName: String?,
    val sizeBytes: Long?,
)

/**
 * Extracts shared file streams from an incoming [Intent.ACTION_SEND] or
 * [Intent.ACTION_SEND_MULTIPLE] intent. Returns null for recents redeliveries, text-only shares
 * without [Intent.EXTRA_STREAM], or when no usable URI remains after filtering.
 */
internal fun sharedFilesFrom(context: Context, intent: Intent): SharedFiles? {
    val uris = when (intent.action) {
        Intent.ACTION_SEND -> listOfNotNull(
            IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java),
        )
        Intent.ACTION_SEND_MULTIPLE ->
            IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                ?.filterNotNull()
                .orEmpty()
        else -> emptyList()
    }
    if (uris.isEmpty()) return null

    val streams = uris.map { uri ->
        RawSharedStream(
            uri = uri.toString(),
            scheme = uri.scheme,
            filePath = uri.path,
            lastPathSegment = uri.lastPathSegment,
        )
    }
    val allowedRoots = buildAllowedFileRoots(context)
    return resolveSharedFiles(
        action = intent.action,
        flags = intent.flags,
        streams = streams,
        allowedFileRoots = allowedRoots,
        queryMeta = { raw -> queryStreamMeta(context, Uri.parse(raw.uri), raw) },
    )
}

internal fun resolveSharedFiles(
    action: String?,
    flags: Int,
    streams: List<RawSharedStream>,
    allowedFileRoots: List<String>,
    queryMeta: (RawSharedStream) -> QueriedStreamMeta?,
): SharedFiles? {
    if (flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return null
    if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return null
    if (streams.isEmpty()) return null

    val resolved = mutableListOf<SharedFile>()
    var index = 0
    for (stream in streams) {
        val file = resolveSharedStream(stream, allowedFileRoots, queryMeta, index + 1, fallbackName = null)
            ?: continue
        index++
        resolved += file
    }
    return if (resolved.isEmpty()) null else SharedFiles(resolved)
}

/**
 * One shared stream as a [SharedFile], or null when its scheme or location is not one the app
 * reads. [fallbackName] stands in for a provider that reports no display name, ahead of the Uri's
 * last segment.
 */
internal fun resolveSharedStream(
    stream: RawSharedStream,
    allowedFileRoots: List<String>,
    queryMeta: (RawSharedStream) -> QueriedStreamMeta?,
    fallbackIndex: Int,
    fallbackName: String?,
): SharedFile? {
    when (stream.scheme?.lowercase() ?: return null) {
        "content" -> Unit
        "file" -> {
            val path = stream.filePath ?: return null
            if (!isPathUnderAllowedRoots(path, allowedFileRoots)) return null
        }
        else -> return null
    }
    val meta = queryMeta(stream)
    val name = sanitizeSharedName(
        displayName = meta?.displayName ?: fallbackName,
        lastPathSegment = stream.lastPathSegment,
        fallbackIndex = fallbackIndex,
    )
    return SharedFile(uri = stream.uri, name = name, sizeBytes = meta?.sizeBytes)
}

internal fun sanitizeSharedName(
    displayName: String?,
    lastPathSegment: String?,
    fallbackIndex: Int,
): String {
    val rawCandidate = displayName?.takeIf { it.isNotBlank() }
        ?: lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
        ?: "shared-$fallbackIndex"
    if (isValidFileName(rawCandidate)) return rawCandidate
    val replaced = rawCandidate.replace('/', '_').replace('\u0000', '_')
    return if (isValidFileName(replaced)) replaced else "shared-$fallbackIndex"
}

internal fun isPathUnderAllowedRoots(filePath: String, allowedRoots: List<String>): Boolean {
    if (filePath.isBlank()) return false
    val candidatePath = try {
        File(filePath).canonicalFile.toPath()
    } catch (_: IOException) {
        return false
    } catch (_: SecurityException) {
        return false
    }
    return allowedRoots.any { root ->
        if (root.isBlank()) return@any false
        try {
            val rootPath = File(root).canonicalFile.toPath()
            candidatePath.startsWith(rootPath)
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }
}

internal fun buildAllowedFileRoots(context: Context): List<String> = buildList {
    add(context.dataDir.absolutePath)
    add(context.filesDir.absolutePath)
    add(context.cacheDir.absolutePath)
    context.externalCacheDir?.absolutePath?.let(::add)
    context.getExternalFilesDir(null)?.absolutePath?.let(::add)
    add("/sdcard")
    @Suppress("DEPRECATION")
    Environment.getExternalStorageDirectory()?.absolutePath?.let(::add)
}.distinct()

internal fun queryStreamMeta(context: Context, uri: Uri, raw: RawSharedStream): QueriedStreamMeta? {
    if (raw.scheme.equals("file", ignoreCase = true)) {
        val file = raw.filePath?.let(::File)
        val size = if (file != null && file.isFile) file.length() else null
        return QueriedStreamMeta(displayName = file?.name, sizeBytes = size)
    }
    return try {
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null,
            null,
            null,
        )?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
            val displayName = if (nameIdx >= 0 && !cursor.isNull(nameIdx)) cursor.getString(nameIdx) else null
            val sizeBytes = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else null
            QueriedStreamMeta(displayName = displayName, sizeBytes = sizeBytes)
        }
    } catch (_: SecurityException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: UnsupportedOperationException) {
        null
    }
}

/**
 * Streams [files] from [Context.getContentResolver] into [directory] on [target]. Existing files
 * ask [conflict] whether to replace or skip. Stops at the first failure and reports how many
 * completed before it.
 */
internal suspend fun sendSharedFiles(
    context: Context,
    files: SharedFiles,
    target: FileSystem,
    directory: String,
    conflict: suspend (String) -> ConflictChoice,
    progress: (TransferProgress) -> Unit,
): TransferResult = sendSharedFiles(
    files = files,
    target = target,
    directory = directory,
    openStream = { uri -> context.contentResolver.openInputStream(Uri.parse(uri)) },
    conflict = conflict,
    progress = progress,
)

internal suspend fun sendSharedFiles(
    files: SharedFiles,
    target: FileSystem,
    directory: String,
    openStream: (String) -> InputStream?,
    conflict: suspend (String) -> ConflictChoice,
    progress: (TransferProgress) -> Unit,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
): TransferResult = withContext(ioDispatcher) {
    if (files.files.isEmpty()) {
        return@withContext TransferResult(completed = 0, skipped = 0, failure = null)
    }

    val totalItems = files.files.size
    val totalBytes: Long? = if (files.files.all { it.sizeBytes != null }) {
        files.files.sumOf { it.sizeBytes ?: 0L }
    } else {
        null
    }
    var completed = 0
    var skipped = 0
    var doneItems = 0
    var doneBytes = 0L
    var lastEmitMs = Long.MIN_VALUE

    fun emitProgress(currentName: String?, force: Boolean) {
        val now = nowMs()
        if (force || lastEmitMs == Long.MIN_VALUE || now - lastEmitMs >= PROGRESS_INTERVAL_MS) {
            lastEmitMs = now
            progress(
                TransferProgress(
                    currentName = currentName,
                    doneItems = doneItems,
                    totalItems = totalItems,
                    doneBytes = doneBytes,
                    totalBytes = totalBytes,
                ),
            )
        }
    }

    for (file in files.files) {
        val destPath = childPath(directory, file.name)
        val existing = try {
            target.stat(destPath)
        } catch (e: CancellationException) {
            throw e
        } catch (e: FileOperationException) {
            return@withContext TransferResult(completed, skipped, e.failure, file.name)
        }
        if (existing != null) {
            when (conflict(file.name)) {
                ConflictChoice.Skip -> {
                    skipped++
                    doneItems++
                    emitProgress(file.name, force = false)
                    continue
                }
                ConflictChoice.Replace -> Unit
            }
        }

        val stream = try {
            openStream(file.uri)
        } catch (_: SecurityException) {
            return@withContext TransferResult(completed, skipped, FileFailure.NotFound, file.name)
        } catch (_: FileNotFoundException) {
            return@withContext TransferResult(completed, skipped, FileFailure.NotFound, file.name)
        } catch (_: IllegalArgumentException) {
            return@withContext TransferResult(completed, skipped, FileFailure.NotFound, file.name)
        }
        if (stream == null) {
            return@withContext TransferResult(completed, skipped, FileFailure.NotFound, file.name)
        }

        emitProgress(file.name, force = false)
        try {
            stream.use { input ->
                target.write(destPath, executable = false) { writeChunk ->
                    val buffer = ByteArray(STREAM_BUFFER_BYTES)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        writeChunk(buffer, read)
                        doneBytes += read
                        emitProgress(file.name, force = false)
                    }
                }
            }
            completed++
            doneItems++
        } catch (e: CancellationException) {
            throw e
        } catch (e: FileOperationException) {
            return@withContext TransferResult(completed, skipped, e.failure, file.name)
        } catch (_: IOException) {
            return@withContext TransferResult(completed, skipped, FileFailure.Failed, file.name)
        }
    }

    emitProgress(currentName = null, force = true)
    TransferResult(completed = completed, skipped = skipped, failure = null)
}
