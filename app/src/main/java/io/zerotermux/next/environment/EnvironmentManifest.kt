package io.zerotermux.next.environment

import io.zerotermux.next.common.plainText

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
