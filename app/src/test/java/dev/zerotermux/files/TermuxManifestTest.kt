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
