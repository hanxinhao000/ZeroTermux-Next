package dev.zerotermux.files.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Patterns
import dev.zerotermux.files.ConflictChoice
import dev.zerotermux.files.FileFailure
import dev.zerotermux.files.FileOperationException
import dev.zerotermux.files.SharedFile
import dev.zerotermux.files.SharedFiles
import dev.zerotermux.files.TERMUX_DOWNLOADS
import dev.zerotermux.files.TERMUX_FILE_EDITOR
import dev.zerotermux.files.TERMUX_GUEST_FILES_ROOT
import dev.zerotermux.files.TERMUX_URL_OPENER
import dev.zerotermux.files.TermuxShareRequest
import dev.zerotermux.files.termuxShareRequest
import java.io.File
import java.io.IOException
import java.io.InputStream

private val MAGNET = Regex("magnet:\\?xt=urn:btih:.*?")

/** Whether shared text is a link the URL opener takes: a web URL or a magnet link. */
internal fun isSharedTextAnUrl(text: String?): Boolean =
    !text.isNullOrEmpty() && (Patterns.WEB_URL.matcher(text).matches() || MAGNET.matches(text))

/** Reads what the receiver was started with. */
internal fun termuxShareRequestFrom(intent: Intent): TermuxShareRequest {
    val data = intent.data
    val stream = if (intent.action == Intent.ACTION_SEND) {
        androidx.core.content.IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
    } else {
        null
    }
    return termuxShareRequest(
        action = intent.action,
        type = intent.type,
        scheme = intent.scheme,
        text = intent.getStringExtra(Intent.EXTRA_TEXT),
        stream = stream?.toString(),
        data = data?.toString(),
        // A `#` is legal in a file name: everything after the scheme belongs to the path.
        dataFilePath = data?.path?.let { path -> data.fragment?.let { "$path#$it" } ?: path },
        title = intent.getStringExtra(Intent.EXTRA_TITLE),
        subject = intent.getStringExtra(Intent.EXTRA_SUBJECT),
        isUrl = ::isSharedTextAnUrl,
    )
}

/** What the person sees to start with: the shared file's name, from its provider or the intent. */
internal fun suggestedShareName(context: Context, request: TermuxShareRequest): String? = when (request) {
    is TermuxShareRequest.Stream -> {
        val raw = RawSharedStream(
            uri = request.uri,
            scheme = Uri.parse(request.uri).scheme,
            filePath = Uri.parse(request.uri).path,
            lastPathSegment = Uri.parse(request.uri).lastPathSegment,
        )
        resolveSharedStream(
            stream = raw,
            allowedFileRoots = buildAllowedFileRoots(context),
            queryMeta = { queryStreamMeta(context, Uri.parse(it.uri), it) },
            fallbackIndex = 1,
            fallbackName = request.suggestedName,
        )?.name
    }
    is TermuxShareRequest.Text -> request.suggestedName
    else -> null
}

internal sealed interface TermuxShareSave {
    /** [guestPath] is where the file now is, as scripts in the environment see it. */
    data class Saved(val guestPath: String) : TermuxShareSave

    data class Failed(val failure: FileFailure) : TermuxShareSave
}

/** Where received files go inside the environment, as scripts see it. */
internal fun termuxDownloadsGuestDirectory(): String = "$TERMUX_GUEST_FILES_ROOT/home/$TERMUX_DOWNLOADS"

/**
 * Saves the received [request] as [name] in `~/downloads`, replacing a file of that name as the
 * official receiver does. The file is written through the files tree, so it is atomic and takes the
 * environment's owner and links the same way every other write into it does.
 */
internal suspend fun saveTermuxShare(
    filesDir: File,
    access: TermuxFileAccess,
    request: TermuxShareRequest,
    name: String,
    openStream: (String) -> InputStream?,
): TermuxShareSave {
    val directory = File(access.home, TERMUX_DOWNLOADS)
    if (!directory.isDirectory && !directory.mkdirs()) return TermuxShareSave.Failed(FileFailure.PermissionDenied)
    if (!isValidFileName(name)) return TermuxShareSave.Failed(FileFailure.InvalidName)
    val target = termuxFileSystem(filesDir, access.environment)
    val guestPath = "${termuxDownloadsGuestDirectory()}/$name"
    val result = when (request) {
        is TermuxShareRequest.Stream -> sendSharedFiles(
            files = SharedFiles(listOf(SharedFile(request.uri, name, sizeBytes = null))),
            target = target,
            directory = termuxDownloadsGuestDirectory(),
            openStream = openStream,
            conflict = { ConflictChoice.Replace },
            progress = {},
        ).failure
        is TermuxShareRequest.Text -> try {
            val bytes = request.text.toByteArray(Charsets.UTF_8)
            target.write(guestPath, executable = false) { write -> write(bytes, bytes.size) }
            null
        } catch (e: FileOperationException) {
            e.failure
        } catch (_: IOException) {
            FileFailure.Failed
        }
        else -> error("Only a stream or text is saved")
    }
    return if (result == null) TermuxShareSave.Saved(guestPath) else TermuxShareSave.Failed(result)
}
