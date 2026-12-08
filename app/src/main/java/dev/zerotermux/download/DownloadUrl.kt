package dev.zerotermux.download

import java.net.URI

/**
 * How a download url resolves: [SitePath] is a path relative to the site root, fetched
 * from every configured site; [Absolute] is a full http(s) address fetched from its own
 * host only. Catalog parsing and the installers share [parseDownloadUrl], so a url
 * accepted at parse time resolves the same way at download time.
 */
internal sealed interface DownloadUrl {
    data class SitePath(val path: String) : DownloadUrl
    data class Absolute(val site: DownloadSite, val path: String) : DownloadUrl
}

/**
 * Parses [url] into the [DownloadUrl] the downloader will use, or null when it is not a
 * fetchable address. Absolute urls must be http(s) with a real authority and a non-empty
 * path; relative urls must be a non-blank path without a leading "/", which would read as
 * host-absolute rather than site-relative. The suffix after the authority is kept
 * verbatim, so query strings survive the split exactly as before.
 */
internal fun parseDownloadUrl(url: String): DownloadUrl? {
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase()
    if (scheme != null) {
        if (scheme != "http" && scheme != "https") return null
        if (uri.host.isNullOrBlank()) return null
        val pathStart = url.indexOf('/', url.indexOf("://") + 3)
        if (pathStart < 0) return null
        val path = url.substring(pathStart + 1)
        if (path.isEmpty()) return null
        return DownloadUrl.Absolute(DownloadSite(url.substring(0, pathStart)), path)
    }
    if (uri.host != null) return null
    val path = uri.rawPath
    if (path.isNullOrBlank() || path.startsWith("/")) return null
    return DownloadUrl.SitePath(url)
}
