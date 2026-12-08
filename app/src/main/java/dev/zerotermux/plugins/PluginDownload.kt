package dev.zerotermux.plugins

import dev.zerotermux.download.DownloadChunks
import java.io.File

/** Why a catalog plugin package could not be downloaded; the page maps each to its own text. */
internal enum class PluginDownloadFailure { Unreachable, Failed, NoProgress, Verify, Space }

/**
 * Where the download of one catalog plugin package stands, keyed by plugin id in
 * `PluginPackageDownloads`. [Ready] means the file passed verification and waits for the
 * install confirm page; it never reaches the detail page itself.
 */
internal sealed interface PluginDownloadState {
    data class Downloading(val downloadedBytes: Long, val totalBytes: Long) : PluginDownloadState

    /** The verified `.ztplugin`; [installScope] is the environment set picked for the install. */
    data class Ready(val file: File, val installScope: Set<Long>?) : PluginDownloadState

    data class Failed(val kind: PluginDownloadFailure) : PluginDownloadState
}

/** What to fetch for one catalog plugin install or update (doc/runtime.md, Download site and catalog). */
internal data class PluginPackageRequest(
    val pluginId: String,
    /** Site-relative path or full https address, as the catalog declares it. */
    val url: String,
    val sha256: String,
    val size: Long,
    val chunks: DownloadChunks?,
    /** Environments picked on the detail page; null means every applicable environment. */
    val installScope: Set<Long>? = null,
)
