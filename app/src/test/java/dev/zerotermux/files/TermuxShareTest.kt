package dev.zerotermux.files

import org.junit.Assert.assertEquals
import org.junit.Test

class TermuxShareTest {
    private fun classify(
        action: String? = SEND_ACTION,
        type: String? = "text/plain",
        scheme: String? = null,
        text: String? = null,
        stream: String? = null,
        data: String? = null,
        path: String? = null,
        title: String? = null,
        subject: String? = null,
    ) = termuxShareRequest(
        action, type, scheme, text, stream, data, path, title, subject,
        isUrl = { it.startsWith("http") || it.startsWith("magnet:") },
    )

    @Test
    fun `a sent stream is saved under its title`() {
        assertEquals(
            TermuxShareRequest.Stream("content://m/1", "Holiday"),
            classify(type = "image/jpeg", stream = "content://m/1", title = "Holiday"),
        )
    }

    @Test
    fun `a stream wins over text`() {
        assertEquals(
            TermuxShareRequest.Stream("content://m/1", null),
            classify(stream = "content://m/1", text = "hello"),
        )
    }

    @Test
    fun `a shared link goes to the url opener`() {
        assertEquals(TermuxShareRequest.Url("https://e.org/x"), classify(text = "https://e.org/x"))
        assertEquals(TermuxShareRequest.Url("magnet:?xt=urn:btih:abc"), classify(text = "magnet:?xt=urn:btih:abc"))
    }

    @Test
    fun `other text is saved as a txt file named after the subject, else the title`() {
        assertEquals(TermuxShareRequest.Text("hi", "Note.txt"), classify(text = "hi", subject = "Note", title = "T"))
        assertEquals(TermuxShareRequest.Text("hi", "T.txt"), classify(text = "hi", title = "T"))
        assertEquals(TermuxShareRequest.Text("hi", null), classify(text = "hi"))
    }

    @Test
    fun `a send with neither stream nor text has no content`() {
        assertEquals(TermuxShareRequest.Failure(TermuxShareFailure.NoContent), classify())
    }

    @Test
    fun `a send without a type is read as a view and needs data`() {
        assertEquals(TermuxShareRequest.Failure(TermuxShareFailure.NoData), classify(type = null, text = "x"))
    }

    @Test
    fun `a viewed content uri is saved under its title`() {
        assertEquals(
            TermuxShareRequest.Stream("content://m/1", "T"),
            classify(action = VIEW_ACTION, scheme = "content", data = "content://m/1", title = "T"),
        )
    }

    @Test
    fun `a viewed file keeps its own name and an empty path is refused`() {
        assertEquals(
            TermuxShareRequest.Stream("file:///sdcard/a%20b.txt", "a b.txt"),
            classify(action = VIEW_ACTION, scheme = "file", data = "file:///sdcard/a%20b.txt", path = "/sdcard/a b.txt"),
        )
        assertEquals(
            TermuxShareRequest.Failure(TermuxShareFailure.BadFilePath),
            classify(action = VIEW_ACTION, scheme = "file", data = "file:", path = ""),
        )
    }

    @Test
    fun `a viewed data uri of another scheme is unsupported`() {
        assertEquals(
            TermuxShareRequest.Failure(TermuxShareFailure.Unsupported),
            classify(action = VIEW_ACTION, scheme = "ftp", data = "ftp://x/y"),
        )
    }
}
