package io.zerotermux.next.download

import io.zerotermux.next.BuildConfig

/**
 * A download-site root address; catalog paths hang directly off it. The two published
 * sites mirror the same content, so downloads may be split across both
 * (doc/runtime.md, "Download site and catalog"). The addresses are not kept in the
 * repository: the build fills them from a Gradle property or an environment variable,
 * and a build without them has no sites and shows no download entries.
 */
internal data class DownloadSite(val rootUrl: String) {
    companion object {
        val ALL: List<DownloadSite> = listOfNotNull(
            BuildConfig.DOWNLOAD_SITE_PRIMARY.takeIf { it.isNotBlank() }?.let(::DownloadSite),
            BuildConfig.DOWNLOAD_SITE_MIRROR.takeIf { it.isNotBlank() }?.let(::DownloadSite),
        )
    }
}
