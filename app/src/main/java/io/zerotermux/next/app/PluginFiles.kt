package io.zerotermux.next.app

import android.content.Context
import android.net.Uri
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Copies a picked `.ztplugin` into the cache so the store can read it as a plain File.
 * The document grant only lives as long as the activity, so the copy must happen now.
 */
internal suspend fun copyPluginPackage(context: Context, uri: Uri): File? = withContext(Dispatchers.IO) {
    runCatching {
        val dir = File(context.cacheDir, "plugin-import").apply { mkdirs() }
        // Keep the picked name readable but strip anything that is not a plain file name.
        val name = (uri.lastPathSegment?.substringAfterLast('/') ?: "plugin")
            .map { if (it.isLetterOrDigit() || it == '.' || it == '-' || it == '_') it else '_' }
            .joinToString("")
            .takeLast(80)
            .ifEmpty { "plugin" }
            .let { if (it.endsWith(".ztplugin")) it else "$it.ztplugin" }
        val file = File(dir, name)
        context.contentResolver.openInputStream(uri)?.use { input ->
            file.outputStream().use { input.copyTo(it) }
        } ?: return@runCatching null
        file
    }.getOrNull()
}
