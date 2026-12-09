package dev.zerotermux.sync.data

import dev.zerotermux.sync.SyncAppConfig
import dev.zerotermux.sync.SyncConfiguration
import dev.zerotermux.sync.SyncMethod
import java.io.File
import java.nio.file.Files
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * The per-target baseline files: one file per destination, and writing a new target's
 * baseline removes every other target's file.
 */
class SyncBaselineStoreTest {

    private lateinit var dir: File
    private lateinit var store: SyncBaselineStore

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("sync-baseline-test").toFile()
        store = SyncBaselineStore(dir)
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun webdav(address: String) = SyncConfiguration(SyncMethod.WebDav, address)

    private fun baseline(hosts: String) = SyncBaselineStore.Baseline(
        config = SyncAppConfig(sshHostsJson = hosts),
        keyFingerprints = emptyMap(),
        savedAt = 1L,
    )

    private fun hosts(vararg ids: String): String =
        JSONArray(ids.map { JSONObject("""{"id":"$it"}""") }).toString()

    private fun hostIds(json: String?): List<String> {
        val array = JSONArray(json)
        return (0 until array.length()).map { array.getJSONObject(it).getString("id") }
    }

    @Test
    fun `each target keeps its own baseline until another target writes`() {
        store.write(webdav("https://a.example.com"), baseline(hosts("h1")), 1)
        assertEquals(listOf("h1"), hostIds(store.read(webdav("https://a.example.com"))?.config?.sshHostsJson))

        store.write(webdav("https://b.example.com"), baseline(hosts("h2")), 2)
        assertNull(store.read(webdav("https://a.example.com")))
        assertEquals(listOf("h2"), hostIds(store.read(webdav("https://b.example.com"))?.config?.sshHostsJson))
        assertEquals(1, dir.listFiles()!!.size)
    }

    @Test
    fun `equivalent spellings of one target share the baseline`() {
        store.write(webdav("https://DAV.example.com/sync/"), baseline(hosts("h1")), 1)
        assertNotNull(store.read(webdav("https://dav.example.com/sync")))
    }

    @Test
    fun `a target that never synced reads as no baseline`() {
        assertNull(store.read(webdav("https://none.example.com")))
    }
}
