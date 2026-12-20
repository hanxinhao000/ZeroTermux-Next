package dev.zerotermux.files

/** The Termux environment's files root as scripts inside it see it. */
internal const val TERMUX_GUEST_FILES_ROOT = "/data/data/com.termux/files"

/** The scripts the person provides in `~/bin`, and the folder received files go to. */
internal const val TERMUX_FILE_EDITOR = "bin/termux-file-editor"
internal const val TERMUX_URL_OPENER = "bin/termux-url-opener"
internal const val TERMUX_DOWNLOADS = "downloads"

internal const val SEND_ACTION = "android.intent.action.SEND"
internal const val VIEW_ACTION = "android.intent.action.VIEW"

/** What `termux-open` asks the system to start: the intent the official TermuxOpenReceiver builds. */
internal data class TermuxOpenPlan(
    val action: String,
    /** The data URI for a link, or null when [filePath] is shared or the link is sent as text. */
    val data: String?,
    val type: String?,
    /** The text a SEND of a link carries. */
    val text: String?,
    /** A file in the Termux environment, shared through the files content provider. */
    val filePath: String?,
    val chooser: Boolean,
)

internal sealed interface TermuxOpenOutcome {
    data class Launch(val plan: TermuxOpenPlan) : TermuxOpenOutcome

    /** Why nothing is opened; the receiver logs it, as the official one does. */
    data class Rejected(val reason: TermuxOpenRejection) : TermuxOpenOutcome
}

internal enum class TermuxOpenRejection { NoData, NoPath, NotReadableFile }

/**
 * Decides what `termux-open` opens, step for step as the official receiver does: a link (any
 * scheme but `file`) goes to whatever handles it; a file path is shared through the content
 * provider with its type taken from [contentType] or the extension. A SEND or VIEW action is kept;
 * anything else, and no action at all, opens as VIEW.
 *
 * [path] is the data URI's path with its fragment appended, because a `#` is legal in a file name.
 */
internal fun planTermuxOpen(
    action: String?,
    data: String?,
    scheme: String?,
    path: String?,
    contentType: String?,
    chooser: Boolean,
    mimeForExtension: (String) -> String?,
    isReadableFile: (String) -> Boolean,
): TermuxOpenOutcome {
    if (data == null) return TermuxOpenOutcome.Rejected(TermuxOpenRejection.NoData)
    val intentAction = if (action == SEND_ACTION) SEND_ACTION else VIEW_ACTION
    if (scheme != null && !scheme.equals("file", ignoreCase = true)) {
        val send = intentAction == SEND_ACTION
        return TermuxOpenOutcome.Launch(
            TermuxOpenPlan(
                action = intentAction,
                data = if (send) null else data,
                type = if (send) null else contentType,
                text = if (send) data else null,
                filePath = null,
                chooser = false,
            ),
        )
    }
    if (path.isNullOrEmpty()) return TermuxOpenOutcome.Rejected(TermuxOpenRejection.NoPath)
    if (!isReadableFile(path)) return TermuxOpenOutcome.Rejected(TermuxOpenRejection.NotReadableFile)
    val type = contentType ?: mimeForExtension(
        path.substringAfterLast('/').substringAfterLast('.', "").lowercase(),
    ) ?: "application/octet-stream"
    return TermuxOpenOutcome.Launch(
        TermuxOpenPlan(intentAction, data = null, type = type, text = null, filePath = path, chooser = chooser),
    )
}
