package dev.zerotermux.verify

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The plugin hand-over is safe only while its components stay behind the signature permission.
 * This reads the manifest so a removed or weakened attribute fails the unit tests, not a release.
 */
class PluginFilesManifestTest {

    private val manifest: String = File("src/main/AndroidManifest.xml").readText()

    /** The whole element (opening tag through its end) that carries the attribute [marker]. */
    private fun element(tag: String, marker: String): String {
        val at = manifest.indexOf(marker)
        check(at >= 0) { "no element with $marker" }
        val start = manifest.lastIndexOf("<$tag", at)
        val openEnd = manifest.indexOf('>', at)
        val end = if (manifest[openEnd - 1] == '/') {
            openEnd + 1
        } else {
            manifest.indexOf("</$tag>", openEnd) + "</$tag>".length
        }
        return manifest.substring(start, end)
    }

    @Test
    fun pluginFilesPermissionIsSignatureLevel() {
        val declaration = element("permission", "android:name=\"dev.zerotermux.permission.PLUGIN_FILES\"")
        assertTrue(declaration, declaration.contains("android:protectionLevel=\"signature\""))
    }

    @Test
    fun pluginFilesProviderIsGuardedOnReadAndWrite() {
        val provider = element("provider", "android:name=\".plugins.data.PluginFilesProvider\"")
        assertTrue(provider, provider.contains("android:readPermission=\"dev.zerotermux.permission.PLUGIN_FILES\""))
        assertTrue(provider, provider.contains("android:writePermission=\"dev.zerotermux.permission.PLUGIN_FILES\""))
    }

    @Test
    fun releaseReceiverAndBootReceiverRequireTheSignaturePermission() {
        for (marker in listOf(
            "android:name=\".environment.data.TermuxFileReleaseReceiver\"",
            "android:name=\".plugins.data.PluginTermuxBootReceiver\"",
        )) {
            val receiver = element("receiver", marker)
            assertTrue(receiver, receiver.contains("android:permission=\"dev.zerotermux.permission.PLUGIN_FILES\""))
        }
    }

    @Test
    fun fileProviderRootsOnlyTheEnvironmentsDirectory() {
        val paths = File("src/main/res/xml/hostfile_paths.xml").readText()
        assertTrue(paths, paths.contains("path=\"environments/\""))
    }
}
