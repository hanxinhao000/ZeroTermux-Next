package dev.zerotermux.catalog.data

import dev.zerotermux.BuildConfig
import dev.zerotermux.catalog.Catalog
import dev.zerotermux.catalog.CatalogState
import dev.zerotermux.download.DownloadSite
import dev.zerotermux.download.data.SiteSelector
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext

/**
 * The download-site catalog for the app: catalog.json plus catalog.json.sig are fetched from
 * every configured site in parallel and the first pair that verifies wins; the verified bytes go
 * to [cacheDir] through [CatalogStore.writeCache] so a later offline launch still shows the last
 * good list, timestamped. A site that fails never hides a working one, and when every site fails
 * the cache — or an honest "unreachable" — is what remains (doc/runtime.md, "Download site and
 * catalog").
 */
internal class CatalogRepository(
    private val cacheDir: File,
    private val scope: CoroutineScope,
    private val sites: List<DownloadSite> = DownloadSite.ALL,
    /** The build's catalog signing key, injected like the site addresses; empty without sites. */
    private val publicKey: String = BuildConfig.CATALOG_PUBLIC_KEY,
    /** Test hook: replaces the per-site HTTP pair fetch; null uses [SiteSelector]. */
    private val fetchSite: (suspend (DownloadSite) -> Pair<ByteArray, String>?)? = null,
    private val selector: SiteSelector = SiteSelector(
        sites = sites,
        // The same cap CatalogStore enforces on the cache, so a catalog that verifies is
        // never too big to store.
        maxContentBytes = CatalogStore.MAX_CATALOG_BYTES,
    ),
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

    private val _state = MutableStateFlow<CatalogState>(CatalogState.Loading)
    val state: StateFlow<CatalogState> = _state

    /** False when the build has no download sites; the creation page then offers local sources only. */
    val configured: Boolean get() = sites.isNotEmpty()

    private var job: Job? = null

    init {
        refresh()
    }

    /** Re-runs the fetch; a verified cache is shown while the network answer is pending. */
    fun refresh() {
        job?.cancel()
        job = scope.launch { load() }
    }

    private suspend fun load() {
        if (sites.isEmpty()) {
            _state.value = CatalogState.Unconfigured
            return
        }
        val (cached, recordedBaseline) = withContext(dispatcher) {
            CatalogStore.readCache(cacheDir, publicKey) to CatalogStore.readBaseline(cacheDir)
        }
        if (cached != null) _state.value = CatalogState.Ready(cached.catalog, cached.writtenAt)
        // Rollback protection: a catalog is only adopted when it is at least as new as the
        // newest generatedAt this device accepted — the cached catalog's, or the baseline
        // recorded on device when the cache itself is gone.
        val baseline = maxOf(cached?.catalog?.generatedAt ?: 0L, recordedBaseline)
        val fresh = fetchFresh(baseline)
        if (fresh != null) {
            // Both writes run on the IO dispatcher like readCache, and writeCache
            // verifies the signature again before storing. The baseline moves forward
            // first: it records that this generatedAt was accepted, so a lost cache
            // write can only make the next refresh re-adopt the same catalog, never
            // accept an older one.
            withContext(dispatcher) {
                CatalogStore.writeBaseline(cacheDir, fresh.catalog.generatedAt)
                CatalogStore.writeCache(cacheDir, fresh.bytes, fresh.signature, publicKey)
            }
            _state.value = CatalogState.Ready(fresh.catalog, cachedAt = null)
        } else if (_state.value !is CatalogState.Ready) {
            _state.value = CatalogState.Unreachable
        }
        // else: keep showing the verified cache; its timestamp tells the user how old it is.
    }

    /**
     * The first site whose catalog.json and catalog.json.sig pair arrives complete,
     * verifies, and is not older than [minGeneratedAt]; losing sites are cancelled as soon
     * as a winner is known.
     */
    private suspend fun fetchFresh(minGeneratedAt: Long): VerifiedCatalog? = coroutineScope {
        val pending = sites
            .map { site -> async(dispatcher) { fetchVerified(site, minGeneratedAt) } }
            .toMutableList()
        var found: VerifiedCatalog? = null
        while (found == null && pending.isNotEmpty()) {
            val (winner, result) = select<Pair<Deferred<VerifiedCatalog?>, VerifiedCatalog?>> {
                pending.forEach { deferred -> deferred.onAwait { deferred to it } }
            }
            pending.remove(winner)
            found = result
        }
        pending.forEach { it.cancel() }
        found
    }

    /**
     * One site's pair: both files must arrive, the signature must verify, the JSON must
     * parse, and the catalog must not be older than [minGeneratedAt] — an older one is a
     * replayed rollback, so the site counts as failed and the race moves on.
     */
    private suspend fun fetchVerified(site: DownloadSite, minGeneratedAt: Long): VerifiedCatalog? {
        val (bytes, sig) = fetchSite?.invoke(site) ?: fetchSitePair(site) ?: return null
        if (!CatalogStore.verifySignature(bytes, sig, publicKey)) return null
        val catalog = CatalogStore.parse(bytes) ?: return null
        if (catalog.generatedAt < minGeneratedAt) return null
        return VerifiedCatalog(catalog, bytes, sig)
    }

    /** catalog.json and catalog.json.sig from one site over HTTP; null on any failure. */
    private suspend fun fetchSitePair(site: DownloadSite): Pair<ByteArray, String>? = coroutineScope {
        val catalogBytes = async(dispatcher) {
            selector.get(site, CatalogStore.CATALOG_FILE)
        }
        val signature = async(dispatcher) {
            selector.get(site, CatalogStore.SIGNATURE_FILE)?.toString(Charsets.UTF_8)
        }
        // The signature is tiny and answers first; when it fails the pair is dead, so
        // the catalog download is cancelled — its socket disconnects instead of
        // running out the read timeout.
        val sig = signature.await()
        val bytes = if (sig == null) {
            catalogBytes.cancel()
            null
        } else {
            catalogBytes.await()
        }
        if (bytes == null || sig == null) null else bytes to sig
    }

    private data class VerifiedCatalog(val catalog: Catalog, val bytes: ByteArray, val signature: String)
}
