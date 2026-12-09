package dev.zerotermux.sync.data

import dev.zerotermux.sync.SyncFailure
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The two HTTP transports against [SyncTestServer]: request shapes (methods, paths, auth
 * headers), stat parsing, and the failure kinds each status maps to.
 */
class SyncStoresTest {
    private val servers = mutableListOf<SyncTestServer>()

    @After
    fun tearDown() {
        servers.forEach { it.close() }
    }

    private fun server(webdav: Boolean = true): SyncTestServer =
        SyncTestServer().apply {
            this.webdav = webdav
            start()
            servers += this
        }

    // ---- WebDAV ----

    @Test(timeout = 30_000)
    fun `webdav write read stat round-trip over http with basic auth`() = runBlocking {
        val server = server()
        server.expectedAuth = "Basic " + Base64.getEncoder()
            .encodeToString("alice:s3cret".toByteArray())
        val store = WebDavStore(
            baseUrl = "${server.base}/syncdir",
            username = "alice",
            password = "s3cret",
            allowInsecureHttp = true,
        )

        store.write(SyncObject.Config, "hello".toByteArray(), SyncExpectation.Absent)
        store.write(SyncObject.Keys, "sealed".toByteArray(), SyncExpectation.Absent)

        assertArrayEquals("hello".toByteArray(), store.read(SyncObject.Config)?.data)
        val stat = store.stat(SyncObject.Keys)
        assertEquals(6L, stat?.size)
        assertTrue((stat?.modifiedAtMs ?: 0L) > 0L)

        val methods = server.requests.map { "${it.method} ${it.path}" }
        // MKCOL runs once per store even across several writes.
        assertEquals(1, methods.count { it == "MKCOL /syncdir" })
        assertTrue(methods.contains("PUT /syncdir/config.json"))
        assertTrue(methods.contains("PUT /syncdir/keys.ztenc"))
        assertTrue(methods.contains("PROPFIND /syncdir/keys.ztenc"))
        assertTrue(methods.contains("GET /syncdir/config.json"))
        assertTrue(server.requests.all { it.authorization == server.expectedAuth })
    }

    @Test(timeout = 30_000)
    fun `webdav missing objects read as null`() = runBlocking {
        val server = server()
        val store = WebDavStore("${server.base}/d", "", null, allowInsecureHttp = true)
        assertNull(store.read(SyncObject.Config))
        assertNull(store.stat(SyncObject.Config))
    }

    @Test(timeout = 30_000)
    fun `webdav refused credentials are an auth failure`() = runBlocking {
        val server = server()
        server.expectedAuth = "Basic " + Base64.getEncoder()
            .encodeToString("alice:wrong".toByteArray())
        val store = WebDavStore(
            "${server.base}/d", "alice", "right", allowInsecureHttp = true,
        )
        assertFailure(SyncFailure.Auth) {
            store.write(SyncObject.Config, byteArrayOf(1), SyncExpectation.Absent)
        }
    }

    @Test(timeout = 30_000)
    fun `webdav server errors are remote failures`() = runBlocking {
        val server = server()
        server.forcedStatus = 500
        val store = WebDavStore("${server.base}/d", "", null, allowInsecureHttp = true)
        assertFailure(SyncFailure.Remote) { store.stat(SyncObject.Config) }
    }

    @Test(timeout = 30_000)
    fun `webdav conditional write rejects a stale version`() = runBlocking {
        val server = server()
        val store = WebDavStore("${server.base}/d", "", null, allowInsecureHttp = true)
        store.write(SyncObject.Config, "v1".toByteArray(), SyncExpectation.Absent)
        val read = store.read(SyncObject.Config)
        assertEquals("v1", String(read!!.data))
        assertTrue(read.version != null)

        // Another writer moves the remote before this run's write lands.
        server.putFile("/d/config.json", "other".toByteArray())
        assertFailure(SyncFailure.RemoteChanged) {
            store.write(SyncObject.Config, "v2".toByteArray(), SyncExpectation.Match(read.version))
        }
        // Re-reading sees the new version; the same precondition now matches.
        val fresh = store.read(SyncObject.Config)!!
        store.write(SyncObject.Config, "v2".toByteArray(), SyncExpectation.Match(fresh.version))
        assertEquals("v2", String(store.read(SyncObject.Config)!!.data))
    }

    @Test(timeout = 30_000)
    fun `webdav create over an existing remote fails the absent expectation`() = runBlocking {
        val server = server()
        val store = WebDavStore("${server.base}/d", "", null, allowInsecureHttp = true)
        store.write(SyncObject.Config, "v1".toByteArray(), SyncExpectation.Absent)
        assertFailure(SyncFailure.RemoteChanged) {
            store.write(SyncObject.Config, "v2".toByteArray(), SyncExpectation.Absent)
        }
    }

    @Test
    fun `webdav rejects plain http without the test opt-in`() {
        try {
            WebDavStore("http://example.com/dav", "", null)
            fail("http must be refused")
        } catch (e: IllegalArgumentException) {
            // expected
        }
    }

    // ---- Workers ----

    @Test(timeout = 30_000)
    fun `workers store speaks the v1 api with a bearer token`() = runBlocking {
        val server = server(webdav = false)
        server.expectedAuth = "Bearer s3cr3t-token"
        val store = WorkersStore("${server.base}/worker", "s3cr3t-token", allowInsecureHttp = true)

        store.write(SyncObject.Config, "cfg".toByteArray(), SyncExpectation.Absent)
        store.write(SyncObject.Keys, "keys".toByteArray(), SyncExpectation.Absent)

        assertArrayEquals("cfg".toByteArray(), store.read(SyncObject.Config)?.data)
        val stat = store.stat(SyncObject.Keys)
        assertEquals(4L, stat?.size)
        assertTrue((stat?.modifiedAtMs ?: 0L) > 0L)

        val paths = server.requests.map { "${it.method} ${it.path}" }
        assertTrue("PUT /worker/v1/config" in paths)
        assertTrue("PUT /worker/v1/keys" in paths)
        assertTrue("HEAD /worker/v1/keys" in paths)
        assertTrue("GET /worker/v1/config" in paths)
    }

    @Test(timeout = 30_000)
    fun `workers missing object reads as null`() = runBlocking {
        val server = server(webdav = false)
        val store = WorkersStore(server.base, "t", allowInsecureHttp = true)
        assertNull(store.read(SyncObject.Keys))
        assertNull(store.stat(SyncObject.Keys))
    }

    @Test(timeout = 30_000)
    fun `workers wrong token is an auth failure`() = runBlocking {
        val server = server(webdav = false)
        server.expectedAuth = "Bearer right"
        val store = WorkersStore(server.base, "wrong", allowInsecureHttp = true)
        assertFailure(SyncFailure.Auth) {
            store.write(SyncObject.Config, byteArrayOf(1), SyncExpectation.Absent)
        }
    }

    @Test(timeout = 30_000)
    fun `workers missing kv binding is its own failure`() = runBlocking {
        val server = server(webdav = false)
        server.workersError = "missing_kv_binding"
        val store = WorkersStore(server.base, "t", allowInsecureHttp = true)
        // stat issues HEAD: the kind must arrive via the X-Sync-Error header, not a body.
        assertFailure(SyncFailure.WorkerNoStorage) { store.stat(SyncObject.Config) }
        assertFailure(SyncFailure.WorkerNoStorage) {
            store.write(SyncObject.Config, byteArrayOf(1), SyncExpectation.Absent)
        }
    }

    @Test(timeout = 30_000)
    fun `workers missing token is its own failure`() = runBlocking {
        val server = server(webdav = false)
        server.workersError = "missing_token"
        val store = WorkersStore(server.base, "t", allowInsecureHttp = true)
        assertFailure(SyncFailure.WorkerNoToken) { store.read(SyncObject.Keys) }
    }

    @Test(timeout = 30_000)
    fun `workers rejected token maps to the token failure`() = runBlocking {
        val server = server(webdav = false)
        server.workersError = "unauthorized"
        val store = WorkersStore(server.base, "t", allowInsecureHttp = true)
        assertFailure(SyncFailure.WorkerBadToken) { store.stat(SyncObject.Config) }
        assertFailure(SyncFailure.WorkerBadToken) {
            store.write(SyncObject.Keys, byteArrayOf(1), SyncExpectation.Absent)
        }
    }

    @Test(timeout = 30_000)
    fun `workers conditional write rejects a stale version`() = runBlocking {
        val server = server(webdav = false)
        val store = WorkersStore(server.base, "t", allowInsecureHttp = true)
        store.write(SyncObject.Config, "v1".toByteArray(), SyncExpectation.Absent)
        val read = store.read(SyncObject.Config)!!
        assertEquals("v1", String(read.data))
        assertTrue(read.version != null)

        server.putFile("/v1/config", "other".toByteArray())
        assertFailure(SyncFailure.RemoteChanged) {
            store.write(SyncObject.Config, "v2".toByteArray(), SyncExpectation.Match(read.version))
        }
        val fresh = store.read(SyncObject.Config)!!
        store.write(SyncObject.Config, "v2".toByteArray(), SyncExpectation.Match(fresh.version))
        assertEquals("v2", String(store.read(SyncObject.Config)!!.data))
    }

    private suspend fun assertFailure(kind: SyncFailure, block: suspend () -> Unit) {
        try {
            block()
            fail("expected a SyncException with $kind")
        } catch (e: SyncException) {
            assertEquals(kind, e.failure)
        }
    }
}
