package dev.zerotermux.plugins.data

import dev.zerotermux.download.DownloadRequest
import dev.zerotermux.download.DownloadResult
import dev.zerotermux.download.DownloadSite
import dev.zerotermux.plugins.PluginDownloadFailure
import dev.zerotermux.plugins.PluginDownloadState
import dev.zerotermux.plugins.PluginPackageRequest
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The download hand-off: a verified package waits as Ready for the confirm page with the
 * picked scope attached, every failure kind keeps its own identity, a cancelled download
 * frees its slot, and a bad catalog url fails without touching the network.
 */
class PluginPackageDownloadsTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var dir: File
    private val sites = listOf(DownloadSite("https://a.example"), DownloadSite("https://b.example"))

    @Before
    fun setUp() {
        dir = temporaryFolder.newFolder("plugin-downloads")
    }

    private fun request(
        id: String = "dev.example.plugin",
        url: String = "plugins/$id.ztplugin",
        scope: Set<Long>? = null,
    ) = PluginPackageRequest(
        pluginId = id,
        url = url,
        sha256 = "a".repeat(64),
        size = 100,
        chunks = null,
        installScope = scope,
    )

    private fun downloads(
        fetch: suspend (List<DownloadSite>, DownloadRequest, File, (Long, Long) -> Unit) -> DownloadResult,
    ) = PluginPackageDownloads(
        downloadDir = dir,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        sites = sites,
        networkState = null,
        fetch = fetch,
    )

    private fun awaitState(
        downloads: PluginPackageDownloads,
        id: String,
        timeoutMs: Long = 10_000,
        until: (PluginDownloadState?) -> Boolean = { it != null && it !is PluginDownloadState.Downloading },
    ): PluginDownloadState? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val state = downloads.states.value[id]
            if (until(state)) return state
            Thread.sleep(10)
        }
        return downloads.states.value[id]
    }

    @Test
    fun verifiedPackageWaitsForConfirmWithItsScope() = runBlocking {
        val file = File(dir, "dev.example.plugin.ztplugin")
        file.writeBytes(byteArrayOf(1, 2, 3))
        val downloads = downloads { _, _, target, onProgress ->
            onProgress(40, 100)
            DownloadResult.Success(target, singleConnectionFallback = false)
        }
        downloads.start(request(scope = setOf(1L, 2L)))
        val state = awaitState(downloads, "dev.example.plugin")
        assertTrue(state is PluginDownloadState.Ready)
        state as PluginDownloadState.Ready
        assertEquals(file, state.file)
        assertEquals(setOf(1L, 2L), state.installScope)
        downloads.consume("dev.example.plugin")
        assertNull(downloads.states.value["dev.example.plugin"])
    }

    @Test
    fun siteRelativeUrlFetchesFromEveryConfiguredSite() = runBlocking {
        var seenSites: List<DownloadSite>? = null
        var seenPath: String? = null
        val downloads = downloads { siteList, download, _, _ ->
            seenSites = siteList
            seenPath = download.path
            DownloadResult.Success(File(dir, "x"), false)
        }
        downloads.start(request())
        awaitState(downloads, "dev.example.plugin")
        assertEquals(sites, seenSites)
        assertEquals("plugins/dev.example.plugin.ztplugin", seenPath)
    }

    @Test
    fun absoluteUrlPinsItsOwnSite() = runBlocking {
        var seenSites: List<DownloadSite>? = null
        val downloads = downloads { siteList, _, _, _ ->
            seenSites = siteList
            DownloadResult.Success(File(dir, "x"), false)
        }
        downloads.start(request(url = "https://files.example/plugins/x.ztplugin"))
        awaitState(downloads, "dev.example.plugin")
        assertEquals(listOf(DownloadSite("https://files.example")), seenSites)
    }

    @Test
    fun unusableUrlFailsWithoutFetching() = runBlocking {
        var fetched = false
        val downloads = downloads { _, _, _, _ ->
            fetched = true
            DownloadResult.Success(File(dir, "x"), false)
        }
        downloads.start(request(url = "ftp://files.example/x.ztplugin"))
        val state = awaitState(downloads, "dev.example.plugin")
        assertEquals(PluginDownloadState.Failed(PluginDownloadFailure.Unreachable), state)
        assertTrue(!fetched)
    }

    @Test
    fun failureKindsKeepTheirIdentity() = runBlocking {
        val cases = mapOf(
            DownloadResult.ChecksumMismatch("e", "a") to PluginDownloadFailure.Verify,
            DownloadResult.InsufficientSpace(1, 0) to PluginDownloadFailure.Space,
            DownloadResult.NoProgress(0, "stalled") to PluginDownloadFailure.NoProgress,
            DownloadResult.IoError("boom") to PluginDownloadFailure.Failed,
        )
        var index = 0
        for ((result, kind) in cases) {
            val downloads = downloads { _, _, _, _ -> result }
            val id = "dev.example.p$index"
            downloads.start(request(id = id))
            assertEquals(PluginDownloadState.Failed(kind), awaitState(downloads, id))
            index++
        }
    }

    @Test
    fun cancelledDownloadFreesItsSlot() = runBlocking {
        val downloads = downloads { _, _, _, _ -> awaitCancellation() }
        downloads.start(request())
        // Wait until the download is actually running before cancelling it.
        val deadline = System.currentTimeMillis() + 10_000
        while (downloads.states.value["dev.example.plugin"] !is PluginDownloadState.Downloading &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(10)
        }
        downloads.cancel("dev.example.plugin")
        val deadline2 = System.currentTimeMillis() + 10_000
        while (downloads.states.value.containsKey("dev.example.plugin") &&
            System.currentTimeMillis() < deadline2
        ) {
            Thread.sleep(10)
        }
        assertNull(downloads.states.value["dev.example.plugin"])
    }

    @Test
    fun secondStartIsIgnoredWhileOneIsRunningOrReady() = runBlocking {
        var fetches = 0
        val downloads = downloads { _, _, _, _ ->
            fetches++
            DownloadResult.Success(File(dir, "x"), false)
        }
        downloads.start(request())
        awaitState(downloads, "dev.example.plugin")
        downloads.start(request())
        Thread.sleep(100)
        assertEquals(1, fetches)
    }
}
