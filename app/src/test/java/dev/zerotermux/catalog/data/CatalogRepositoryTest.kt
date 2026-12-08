package dev.zerotermux.catalog.data

import dev.zerotermux.catalog.CatalogState
import dev.zerotermux.catalog.RootfsItem
import dev.zerotermux.download.DownloadSite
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
        generator.initialize(ECGenParameterSpec("secp384r1"))
        keyPair = generator.generateKeyPair()
        publicKey = Base64.getEncoder().encodeToString(keyPair.public.encoded)
    }

    private fun sign(bytes: ByteArray): String {
        val signature = Signature.getInstance("SHA384withECDSA")
        signature.initSign(keyPair.private)
        signature.update(bytes)
        return Base64.getEncoder().encodeToString(signature.sign())
    }

    /** A catalog with one rootfs item whose id marks which site produced it. */
    private fun catalogBytes(itemId: String, generatedAt: Long = 1_700_000_000): ByteArray {
        val catalog = JSONObject()
            .put("schema", 1)
            .put("generatedAt", generatedAt)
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
        assertTrue(File(cacheDir, CatalogStore.CACHE_FILE).isFile)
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
        assertTrue(!File(cacheDir, CatalogStore.CACHE_FILE).exists())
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
        // Damage the stored record; the signature no longer verifies so the cache is dead.
        File(cacheDir, CatalogStore.CACHE_FILE).writeBytes(ByteArray(64) { 7 })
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
    fun catalogWithoutGeneratedAtIsUnreachable() = runBlocking {
        // generatedAt is required: without it there is no rollback baseline to trust,
        // so even a validly signed catalog is refused.
        val broken = """{"schema":1,"items":[]}""".toByteArray(Charsets.UTF_8)
        val repository = repository(listOf(siteA)) { broken to sign(broken) }
        assertEquals(CatalogState.Unreachable, awaitState(repository))
        assertTrue(!File(cacheDir, CatalogStore.CACHE_FILE).exists())
    }

    @Test
    fun olderSignedCatalogDoesNotReplaceTheCache() = runBlocking {
        // A still-valid signature on an older catalog is a replayed rollback: it must not
        // be adopted even though it verifies.
        val rollback = catalogBytes("rollback", generatedAt = 1_000)
        val current = catalogBytes("current", generatedAt = 2_000)
        assertTrue(CatalogStore.writeCache(cacheDir, current, sign(current), publicKey))
        val repository = repository(listOf(siteA)) { rollback to sign(rollback) }
        val state = awaitState(repository)
        assertEquals(listOf("current"), rootfsIds(state))
        assertTrue((state as CatalogState.Ready).cachedAt != null)
        // The rejected fetch finishes shortly after the state settles; the cache on disk
        // must still hold the newer catalog.
        delay(300)
        assertEquals(2_000L, CatalogStore.readCache(cacheDir, publicKey)?.catalog?.generatedAt)
    }

    @Test
    fun rollbackBaselineSurvivesCacheLoss() = runBlocking {
        val fresh = catalogBytes("fresh", generatedAt = 2_000)
        val first = repository(listOf(siteA)) { fresh to sign(fresh) }
        awaitState(first) { it is CatalogState.Ready && it.cachedAt == null }
        assertEquals(2_000L, CatalogStore.readBaseline(cacheDir))

        // The cache record is gone but the baseline remains; an older replay must not
        // come back even though there is no cached catalog left to compare against.
        assertTrue(File(cacheDir, CatalogStore.CACHE_FILE).delete())
        val replay = catalogBytes("replay", generatedAt = 1_000)
        val second = repository(listOf(siteA)) { replay to sign(replay) }
        assertEquals(CatalogState.Unreachable, awaitState(second))
        assertTrue(!File(cacheDir, CatalogStore.CACHE_FILE).exists())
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
