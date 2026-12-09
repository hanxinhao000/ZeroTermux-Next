package dev.zerotermux.sync

import java.net.URI
import java.security.MessageDigest

/**
 * The identity of a sync destination, used to keep one baseline per target. It covers the
 * method and the location only: the WebDAV password and the Workers token live in the
 * secrets store, and the SFTP authentication choice does not move the files, so rotating
 * credentials keeps the baseline while pointing at another address, port, user or
 * directory starts a fresh one. Normalization folds the spellings that name the same
 * collection — URL scheme/host case, default ports, trailing slashes — into one key, and
 * the result is a SHA-256 hex digest, safe to use as a file name.
 */
internal fun SyncConfiguration.targetKey(): String {
    val material = when (method) {
        SyncMethod.WebDav, SyncMethod.Workers ->
            listOf(method.name, normalizeUrl(address)).joinToString(UNIT_SEPARATOR)
        SyncMethod.Sftp -> listOf(
            method.name,
            address.trim().lowercase(),
            port.toString(),
            username.trim(),
            normalizeDirectory(directory),
        ).joinToString(UNIT_SEPARATOR)
    }
    return MessageDigest.getInstance("SHA-256")
        .digest(material.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}

/**
 * The canonical spelling of a sync URL: scheme and host lowercased, the default port
 * dropped, trailing slashes and the fragment removed — none of them change which
 * collection the store addresses. Input that does not parse as an absolute URI falls back
 * to the trimmed text, matching what the stores themselves do with it.
 */
private fun normalizeUrl(raw: String): String {
    val trimmed = raw.trim().trimEnd('/')
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return trimmed
    val scheme = uri.scheme?.lowercase() ?: return trimmed
    val host = uri.host?.lowercase() ?: return trimmed
    val port = uri.port.takeIf { it >= 0 && it != defaultPort(scheme) }
    return buildString {
        append(scheme).append("://")
        uri.rawUserInfo?.let { append(it).append('@') }
        append(host)
        if (port != null) append(':').append(port)
        append(uri.rawPath.orEmpty())
        uri.rawQuery?.let { append('?').append(it) }
    }
}

private fun defaultPort(scheme: String): Int? = when (scheme) {
    "http", "ws" -> 80
    "https", "wss" -> 443
    else -> null
}

/** Trailing slashes folded; "/" stays distinct from the empty directory (the login home). */
private fun normalizeDirectory(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    return trimmed.trimEnd('/').ifEmpty { "/" }
}

private const val UNIT_SEPARATOR = "\u001F"
