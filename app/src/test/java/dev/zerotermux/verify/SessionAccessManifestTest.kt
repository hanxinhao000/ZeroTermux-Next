package dev.zerotermux.verify

import dev.zerotermux.terminal.data.SessionAccessProtocol
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The session access service hands a shell to whoever binds it, so it must stay behind the
 * signature permission. This reads the manifest so a removed or weakened attribute fails the
 * unit tests, not a release.
 */
class SessionAccessManifestTest {

    private val manifest: String = File("src/main/AndroidManifest.xml").readText()

    private fun element(tag: String, marker: String): String {
        val at = manifest.indexOf(marker)
        check(at >= 0) { "no element with $marker" }
        val start = manifest.lastIndexOf("<$tag", at)
        val end = manifest.indexOf("/>", at).let { if (it < 0) manifest.length else it + 2 }
        return manifest.substring(start, end)
    }

    @Test
    fun thePermissionIsSignatureLevel() {
        val declaration = element("permission", "android:name=\"${SessionAccessProtocol.PERMISSION}\"")
        assertTrue(declaration, declaration.contains("android:protectionLevel=\"signature\""))
    }

    @Test
    fun theServiceRequiresThePermission() {
        val service = element("service", "android:name=\".terminal.data.TerminalSessionAccessService\"")
        assertTrue(service, service.contains("android:permission=\"${SessionAccessProtocol.PERMISSION}\""))
    }
}
