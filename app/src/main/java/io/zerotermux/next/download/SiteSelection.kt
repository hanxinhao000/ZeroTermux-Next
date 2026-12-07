package io.zerotermux.next.download

/** Result of asking both download sites for the same small file at once. */
internal sealed interface SiteSelection {
    /** [site] answered first and [content] is the file's bytes. */
    data class Found(val site: DownloadSite, val content: ByteArray) : SiteSelection

    /** Neither site produced a usable answer. */
    data object Unreachable : SiteSelection
}
