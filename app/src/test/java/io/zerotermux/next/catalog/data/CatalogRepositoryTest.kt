package io.zerotermux.next.catalog.data

import io.zerotermux.next.catalog.CatalogState
import io.zerotermux.next.catalog.RootfsItem
import io.zerotermux.next.download.DownloadSite
import java.io.File
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The repository's contract: every configured site is raced, the first verified pair wins, a
 * broken signature or JSON never becomes the shown catalog, and the last verified copy is what
 * an offline launch falls back to.
 */
class CatalogRepositoryTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var cacheDir: File
    private lateinit var keyPair: java.security.KeyPair
    private lateinit var publicKey: String

    private val siteA = DownloadSite("https://a.example")
    private val siteB = DownloadSite("https://b.example")

    @Before
    fun setUp() {
        cacheDir = temporaryFolder.newFolder("catalog-cache")
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"))
        keyPair = generator.generateKeyPair()
        publicKey = Base64.getEncoder().encodeToString(keyPair.public.encoded)
    }

    private fun sign(bytes: ByteArray): String {
        val signature = Signature.getInstance("SHA256withECDSA")
        signature.initSign(keyPair.private)
        signature.update(bytes)
        return Base64.getEncoder().encodeToString(signature.sign())
    }

    /** A catalog with one rootfs item whose id marks which site produced it. */
    private fun catalogBytes(itemId: String): ByteArray {
        val catalog = JSONObject()
            .put("schema", 1)
            .put("generatedAt", 1700000000)
            .put(
                "items",
                org.json.JSONArray().put(
                    JSONObject()
                        .put("kind", "rootfs")
                        .put("id", itemId)
                        .put("origin", "official")
                        .put("version", "1.0")
                        .put("url", "rootfs/$itemId.tar.xz")
                        .put("sha256", "a".repeat(64))
                        .put("size", 1024)
                        .put("name", JSONObject().put("en", "Test $itemId").put("zh", "测试$itemId"))
                        .put("summary", JSONObject().put("en", "summary").put("zh", "简介"))
                        .put("distribution", "debian")
                        .put("release", "trixie")
                        .put("arch", org.json.JSONArray().put("arm64"))
                        .put("format", "rootfs-tar")
                        .put("compression", "xz")
                        .put("installedSize", 2048),
                ),
            )
        return catalog.toString().toByteArray(Charsets.UTF_8)
    }

    private fun repository(
        sites: List<DownloadSite>,
        fetch: suspend (DownloadSite) -> Pair<ByteArray, String>?,
    ) = CatalogRepository(
        cacheDir = cacheDir,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        sites = sites,
        publicKey = publicKey,
        fetchSite = fetch,
        dispatcher = Dispatchers.Default,
    )

    private fun awaitState(
        repository: CatalogRepository,
        timeoutMs: Long = 10_000,
        until: (CatalogState) -> Boolean = { it !is CatalogState.Loading },
    ): CatalogState {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val state = repository.state.value
            if (until(state)) return state
            Thread.sleep(10)
        }
        return repository.state.value
    }

    private fun rootfsIds(state: CatalogState): List<String> =
        (state as? CatalogState.Ready)?.catalog?.items
            ?.filterIsInstance<RootfsItem>()
            ?.map { it.id }
            .orEmpty()

    @Test
    fun failingSiteDoesNotHideTheWorkingOne() = runBlocking {
        val bytesB = catalogBytes("from-b")
        val repository = repository(listOf(siteA, siteB)) { site ->
            when (site) {
                siteA -> {
                    delay(150) // still in flight while B answers
                    null
                }
                else -> bytesB to sign(bytesB)
            }
        }
        val state = awaitState(repository)
        assertEquals(listOf("from-b"), rootfsIds(state))
        assertTrue(File(cacheDir, CatalogStore.CATALOG_FILE).isFile)
        assertTrue(File(cacheDir, CatalogStore.SIGNATURE_FILE).isFile)
    }

    @Test
    fun fasterValidSiteWinsTheRace() = runBlocking {
        val bytesA = catalogBytes("slow-a")
        val bytesB = catalogBytes("fast-b")
        val repository = repository(listOf(siteA, siteB)) { site ->
            when (site) {
                siteA -> {
                    delay(200)
                    bytesA to sign(bytesA)
                }
                else -> bytesB to sign(bytesB)
            }
        }
        val state = awaitState(repository)
        assertEquals(listOf("fast-b"), rootfsIds(state))
    }

    @Test
    fun badSignatureIsUnreachableAndNeverCached() = runBlocking {
        val bytes = catalogBytes("item")
        val repository = repository(listOf(siteA)) { bytes to "AAAA" }
        val state = awaitState(repository)
        assertEquals(CatalogState.Unreachable, state)
        assertTrue(!File(cacheDir, CatalogStore.CATALOG_FILE).exists())
    }

    @Test
    fun tamperedCatalogJsonIsUnreachable() = runBlocking {
        val bytes = catalogBytes("item")
        val other = catalogBytes("other")
        // Signature is valid for `bytes`, but the pair fetch hands back `other` — impossible
        // over HTTP, possible through the injected hook; verification must still reject it.
        val repository = repository(listOf(siteA)) { other to sign(bytes) }
        assertEquals(CatalogState.Unreachable, awaitState(repository))
    }

    @Test
    fun verifiedCacheIsShownWhenEverySiteFails() = runBlocking {
        val bytes = catalogBytes("cached")
        assertTrue(CatalogStore.writeCache(cacheDir, bytes, sign(bytes), publicKey))
        val repository = repository(listOf(siteA)) { null }
        val state = awaitState(repository)
        assertEquals(listOf("cached"), rootfsIds(state))
        assertTrue((state as CatalogState.Ready).cachedAt != null)
    }

    @Test
    fun unreachableWithoutCache() = runBlocking {
        val repository = repository(listOf(siteA, siteB)) { null }
        assertEquals(CatalogState.Unreachable, awaitState(repository))
    }

    @Test
    fun noSitesMeansUnconfigured() = runBlocking {
        val repository = repository(emptyList()) { null }
        assertEquals(CatalogState.Unconfigured, awaitState(repository))
        assertTrue(!repository.configured)
    }

    @Test
    fun corruptCacheIsIgnored() = runBlocking {
        val bytes = catalogBytes("cached")
        assertTrue(CatalogStore.writeCache(cacheDir, bytes, sign(bytes), publicKey))
        // Damage the stored catalog; the signature no longer verifies so the cache is dead.
        File(cacheDir, CatalogStore.CATALOG_FILE).writeBytes(ByteArray(64) { 7 })
        val repository = repository(listOf(siteA)) { null }
        assertEquals(CatalogState.Unreachable, awaitState(repository))
    }

    @Test
    fun skippedEntriesDoNotFailTheCatalog() = runBlocking {
        // A catalog whose only item is invalid parses to an empty item list plus a skipped entry.
        val broken = """{"schema":1,"generatedAt":0,"items":[{"kind":"rootfs","id":"x"}]}"""
            .toByteArray(Charsets.UTF_8)
        val repository = repository(listOf(siteA)) { broken to sign(broken) }
        val state = awaitState(repository)
        assertTrue(rootfsIds(state).isEmpty())
        assertEquals(1, (state as CatalogState.Ready).catalog.skipped.size)
        assertNull(state.catalog.items.firstOrNull() as? RootfsItem)
    }

    @Test
    fun refreshReplacesStaleCache() = runBlocking {
        val oldBytes = catalogBytes("old")
        assertTrue(CatalogStore.writeCache(cacheDir, oldBytes, sign(oldBytes), publicKey))
        val newBytes = catalogBytes("new")
        val repository = repository(listOf(siteA)) { newBytes to sign(newBytes) }
        // The verified cache shows first; wait for the network answer that replaces it.
        val state = awaitState(repository) { it is CatalogState.Ready && it.cachedAt == null }
        assertEquals(listOf("new"), rootfsIds(state))
        assertNull((state as CatalogState.Ready).cachedAt)
        // The cache on disk now holds the fresh catalog too.
        val cached = CatalogStore.readCache(cacheDir, publicKey)
        assertEquals(listOf("new"), cached?.catalog?.items?.filterIsInstance<RootfsItem>()?.map { it.id })
    }

    @Test
    fun randomGarbageSignatureFails() {
        val bytes = catalogBytes("x")
        val random = Random(7)
        val garbage = ByteArray(64) { random.nextInt(256).toByte() }
        assertTrue(!CatalogStore.verifySignature(bytes, Base64.getEncoder().encodeToString(garbage), publicKey))
    }
}
