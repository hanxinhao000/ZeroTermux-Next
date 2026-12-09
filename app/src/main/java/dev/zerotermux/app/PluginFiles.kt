package dev.zerotermux.app

import android.content.Context
import android.net.Uri
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Copies a picked `.ztplugin` into the app's files directory so the store can read it as a
 * plain File. cacheDir is off limits — installd may purge its contents at any time, and the
 * confirm page can sit on the copy for a while. The document grant only lives as long as
 * the activity, so the copy must happen now.
 */
internal suspend fun copyPluginPackage(context: Context, uri: Uri): File? = withContext(Dispatchers.IO) {
    runCatching {
        val dir = File(context.filesDir, "plugin-import").apply { mkdirs() }
        // Copies from interrupted imports are swept once they are too old to still be in use.
        val staleBefore = System.currentTimeMillis() - STALE_IMPORT_MS
        dir.listFiles()?.forEach { if (it.lastModified() < staleBefore) it.delete() }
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

/** How long a copied package may sit unimported before the next import sweeps it. */
private const val STALE_IMPORT_MS = 24L * 60 * 60 * 1000
