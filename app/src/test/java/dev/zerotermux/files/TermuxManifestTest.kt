package dev.zerotermux.files

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TermuxManifestTest {
    private val manifest = File("src/main/AndroidManifest.xml").readText()

    private fun element(tag: String, name: String): String {
        val open = Regex("""<$tag\s[^>]*android:name="$name"[^>]*>""").find(manifest)
            ?: error("$tag $name is not in the manifest")
        if (open.value.endsWith("/>")) return open.value
        val close = manifest.indexOf("</$tag>", open.range.last)
        return manifest.substring(open.range.first, close)
    }

    @Test
    fun `the share and view receivers are aliases of one not exported activity`() {
        assertTrue(element("activity", "\\.app\\.TermuxShareReceiverActivity").contains("""android:exported="false""""))
        for (alias in listOf(".files.TermuxFileShareReceiver", ".files.TermuxFileViewReceiver")) {
            val text = element("activity-alias", Regex.escape(alias))
            assertTrue(text.contains("""android:exported="true""""))
            assertTrue(text.contains("""android:targetActivity=".app.TermuxShareReceiverActivity""""))
        }
    }

    @Test
    fun `the aliases take the official types`() {
        val share = element("activity-alias", Regex.escape(".files.TermuxFileShareReceiver"))
        assertTrue(share.contains("android.intent.action.SEND\""))
        listOf("application", "audio", "image", "message", "multipart", "text", "video").forEach {
            assertTrue(it, share.contains("""android:mimeType="$it/*""""))
        }
        val view = element("activity-alias", Regex.escape(".files.TermuxFileViewReceiver"))
        assertTrue(view.contains("android.intent.action.VIEW"))
        assertFalse(view.contains("message/*"))
        assertFalse(view.contains("multipart/*"))
    }

    @Test
    fun `the alias names are the ones the component states switch`() {
        assertTrue(manifest.contains("android:name=\".files.TermuxFileShareReceiver\""))
        assertEquals("dev.zerotermux.files.TermuxFileShareReceiver", dev.zerotermux.files.data.FILE_SHARE_RECEIVER_ALIAS)
        assertEquals("dev.zerotermux.files.TermuxFileViewReceiver", dev.zerotermux.files.data.FILE_VIEW_RECEIVER_ALIAS)
    }

    @Test
    fun `the files provider is guarded by the run command permission and grants uris`() {
        val provider = element("provider", Regex.escape(".files.data.TermuxFilesProvider"))
        assertTrue(provider.contains("""android:authorities="${'$'}{applicationId}.files""""))
        assertTrue(provider.contains("""android:permission="${'$'}{applicationId}.permission.RUN_COMMAND""""))
        assertTrue(provider.contains("""android:grantUriPermissions="true""""))
        assertTrue(provider.contains("""android:exported="true""""))
    }

    @Test
    fun `the open receiver is not exported`() {
        assertTrue(element("receiver", Regex.escape(".files.data.TermuxOpenReceiver")).contains("""android:exported="false""""))
    }
}
