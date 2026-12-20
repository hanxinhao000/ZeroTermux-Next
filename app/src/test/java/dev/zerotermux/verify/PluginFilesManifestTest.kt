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
        // The same attribute also appears on other tags (a uses-permission names the permission too).
        var at = manifest.indexOf(marker)
        while (at >= 0 && manifest.lastIndexOf("<", at) != manifest.lastIndexOf("<$tag", at)) {
            at = manifest.indexOf(marker, at + 1)
        }
        check(at >= 0) { "no $tag element with $marker" }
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
    fun apiSocketServiceRequiresTheSignaturePermission() {
        val service = element("service", "android:name=\".plugins.data.PluginApiSocketService\"")
        assertTrue(service, service.contains("android:permission=\"dev.zerotermux.permission.PLUGIN_FILES\""))
    }

    @Test
    fun theMainAppHoldsThePermissionItsPluginsRequireOfSenders() {
        val use = element("uses-permission", "android:name=\"dev.zerotermux.permission.PLUGIN_FILES\"")
        assertTrue(use, use.startsWith("<uses-permission"))
    }

    @Test
    fun pluginFilesProviderIsGuardedOnReadAndWrite() {
        val provider = element("provider", "android:name=\".plugins.data.PluginFilesProvider\"")
        assertTrue(provider, provider.contains("android:readPermission=\"dev.zerotermux.permission.PLUGIN_FILES\""))
        assertTrue(provider, provider.contains("android:writePermission=\"dev.zerotermux.permission.PLUGIN_FILES\""))
    }

    @Test
    fun releaseReceiverRequiresTheSignaturePermission() {
        val receiver = element("receiver", "android:name=\".environment.data.TermuxFileReleaseReceiver\"")
        assertTrue(receiver, receiver.contains("android:permission=\"dev.zerotermux.permission.PLUGIN_FILES\""))
    }

    @Test
    fun fileProviderRootsOnlyTheEnvironmentsDirectory() {
        val paths = File("src/main/res/xml/hostfile_paths.xml").readText()
        assertTrue(paths, paths.contains("path=\"environments/\""))
    }
}
