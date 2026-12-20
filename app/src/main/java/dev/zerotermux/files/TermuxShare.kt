package dev.zerotermux.files

/** What the Termux share and view receiver was handed, and so what it offers to do. */
internal sealed interface TermuxShareRequest {
    /** A stream to save into `~/downloads`; [suggestedName] starts the name field. */
    data class Stream(val uri: String, val suggestedName: String?) : TermuxShareRequest

    /** Shared text, saved as a file. */
    data class Text(val text: String, val suggestedName: String?) : TermuxShareRequest

    /** A shared link, handed to `~/bin/termux-url-opener` without asking. */
    data class Url(val url: String) : TermuxShareRequest

    data class Failure(val reason: TermuxShareFailure) : TermuxShareRequest
}

internal enum class TermuxShareFailure { NoContent, NoData, BadFilePath, Unsupported }

/**
 * Classifies an incoming SEND or VIEW the way the official FileReceiverActivity does: a SEND with
 * a type takes its stream, else its text (a link goes straight to the URL opener, other text is
 * saved as `<subject or title>.txt`); anything else is a VIEW of its data URI.
 */
internal fun termuxShareRequest(
    action: String?,
    type: String?,
    scheme: String?,
    text: String?,
    stream: String?,
    data: String?,
    dataFilePath: String?,
    title: String?,
    subject: String?,
    isUrl: (String) -> Boolean,
): TermuxShareRequest {
    if (action == SEND_ACTION && type != null) {
        if (stream != null) return TermuxShareRequest.Stream(stream, title)
        if (text == null) return TermuxShareRequest.Failure(TermuxShareFailure.NoContent)
        if (isUrl(text)) return TermuxShareRequest.Url(text)
        val name = (subject ?: title)?.let { "$it.txt" }
        return TermuxShareRequest.Text(text, name)
    }
    if (data == null) return TermuxShareRequest.Failure(TermuxShareFailure.NoData)
    return when (scheme?.lowercase()) {
        "content" -> TermuxShareRequest.Stream(data, title)
        "file" ->
            if (dataFilePath.isNullOrEmpty()) {
                TermuxShareRequest.Failure(TermuxShareFailure.BadFilePath)
            } else {
                TermuxShareRequest.Stream(data, dataFilePath.substringAfterLast('/'))
            }
        else -> TermuxShareRequest.Failure(TermuxShareFailure.Unsupported)
    }
}
