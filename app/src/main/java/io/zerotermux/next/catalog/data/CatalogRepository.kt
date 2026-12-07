package io.zerotermux.next.catalog.data

import io.zerotermux.next.catalog.Catalog
import io.zerotermux.next.catalog.CatalogState
import io.zerotermux.next.download.DownloadSite
import io.zerotermux.next.download.data.SiteSelector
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
    private val allowInsecureHttp: Boolean = false,
    private val publicKey: String = CatalogStore.PUBLIC_KEY,
    /** Test hook: replaces the per-site HTTP pair fetch; null uses [SiteSelector]. */
    private val fetchSite: (suspend (DownloadSite) -> Pair<ByteArray, String>?)? = null,
    private val selector: SiteSelector = SiteSelector(
        sites = sites,
        allowInsecureHttp = allowInsecureHttp,
        // catalog.json is capped at 4 MiB by CatalogStore; the cap here only bounds the read.
        maxContentBytes = 5 * 1024 * 1024,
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
        val cached = kotlinx.coroutines.withContext(dispatcher) {
            CatalogStore.readCache(cacheDir, publicKey)
        }
        if (cached != null) _state.value = CatalogState.Ready(cached.catalog, cached.writtenAt)
        val fresh = fetchFresh()
        if (fresh != null) {
            // writeCache verifies the signature again before storing, so a cache write can
            // never persist unverified bytes.
            CatalogStore.writeCache(cacheDir, fresh.bytes, fresh.signature, publicKey)
            _state.value = CatalogState.Ready(fresh.catalog, cachedAt = null)
        } else if (_state.value !is CatalogState.Ready) {
            _state.value = CatalogState.Unreachable
        }
        // else: keep showing the verified cache; its timestamp tells the user how old it is.
    }

    /**
     * The first site whose catalog.json and catalog.json.sig pair arrives complete and verifies;
     * losing sites are cancelled as soon as a winner is known.
     */
    private suspend fun fetchFresh(): VerifiedCatalog? = coroutineScope {
        val pending = sites
            .map { site -> async(dispatcher) { fetchVerified(site) } }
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

    /** One site's pair: both files must arrive, the signature must verify and the JSON must parse. */
    private suspend fun fetchVerified(site: DownloadSite): VerifiedCatalog? {
        val (bytes, sig) = fetchSite?.invoke(site) ?: fetchSitePair(site) ?: return null
        if (!CatalogStore.verifySignature(bytes, sig, publicKey)) return null
        val catalog = CatalogStore.parse(bytes) ?: return null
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
        val bytes = catalogBytes.await() ?: return@coroutineScope null
        val sig = signature.await() ?: return@coroutineScope null
        bytes to sig
    }

    private data class VerifiedCatalog(val catalog: Catalog, val bytes: ByteArray, val signature: String)
}
