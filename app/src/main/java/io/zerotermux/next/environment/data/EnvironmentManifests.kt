package io.zerotermux.next.environment.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.provider.DocumentsContract
import org.json.JSONObject
import io.zerotermux.next.common.plainText
import io.zerotermux.next.environment.Distribution

private const val MAX_PREVIEW_BYTES = 8192
internal const val PREVIEW_EXTENSION = ".ztpreview"

internal data class PreviewManifest(val distribution: Distribution, val name: String, val filename: String)

/**
 * A generic binary type, so the system file picker keeps the .ztpreview name as written instead of
 * appending ".json" and showing a different extension from the one the app describes.
 */
internal const val PREVIEW_MIME = "application/octet-stream"

internal fun previewFilename(name: String): String =
    name.plainText().map { if (it.isLetterOrDigit() || it in " -_.") it else '_' }
        .joinToString("").trim().take(72).trim('.').ifBlank { "ZeroTermux" } + PREVIEW_EXTENSION

internal fun writePreviewManifests(context: Context, tree: Uri, manifests: List<PreviewManifest>): Int {
    val resolver = context.contentResolver
    val folder = runCatching {
        DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
    }.getOrNull() ?: return 0
    return manifests.count { manifest ->
        val document = runCatching {
            DocumentsContract.createDocument(resolver, folder, PREVIEW_MIME, manifest.filename)
        }.getOrNull() ?: return@count false
        writePreviewManifest(context, document, manifest.distribution, manifest.name)
    }
}

internal fun writePreviewManifest(
    context: Context,
    uri: Uri,
    distribution: Distribution,
    name: String,
): Boolean = runCatching {
    if (distribution == Distribution.Termux || name.isBlank() || name.any(Char::isISOControl)) return false
    val data = JSONObject()
        .put("format", "zerotermux-preview")
        .put("version", 1)
        .put("distribution", distribution.name)
        .put("name", name)
        .toString()
        .toByteArray(Charsets.UTF_8)
    if (data.size > MAX_PREVIEW_BYTES) return false
    val stream = context.contentResolver.openOutputStream(uri, "wt") ?: return false
    stream.use { it.write(data) }
    true
}.getOrDefault(false)

internal fun readPreviewManifest(context: Context, uri: Uri): PreviewManifest? = runCatching {
    val resolver = context.contentResolver
    val filename = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        ?: return null
    // Documents providers may append the JSON extension associated with the declared MIME type.
    if (!filename.endsWith(PREVIEW_EXTENSION, ignoreCase = true) &&
        !filename.endsWith("$PREVIEW_EXTENSION.json", ignoreCase = true)
    ) return null

    val data = ByteArray(MAX_PREVIEW_BYTES + 1)
    var length = 0
    resolver.openInputStream(uri)?.use { input ->
        while (length < data.size) {
            val read = input.read(data, length, data.size - length)
            if (read <= 0) break
            length += read
        }
    } ?: return null
    if (length !in 1..MAX_PREVIEW_BYTES) return null
    val manifest = JSONObject(String(data, 0, length, Charsets.UTF_8))
    if (manifest.optString("format") != "zerotermux-preview" || manifest.optInt("version") != 1) return null
    val distribution = Distribution.entries.firstOrNull {
        it != Distribution.Termux && it.name == manifest.optString("distribution")
    } ?: return null
    val name = manifest.optString("name").trim().takeIf {
        it.isNotBlank() && it.none(Char::isISOControl)
    } ?: return null
    PreviewManifest(distribution, name, filename)
}.getOrNull()
