package io.zerotermux.next.catalog.data

import java.io.File
import java.net.URI
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import io.zerotermux.next.catalog.Catalog
import io.zerotermux.next.catalog.CatalogChunks
import io.zerotermux.next.catalog.CatalogItem
import io.zerotermux.next.catalog.CatalogOrigin
import io.zerotermux.next.catalog.CachedCatalog
import io.zerotermux.next.catalog.PluginItem
import io.zerotermux.next.catalog.RootfsFormat
import io.zerotermux.next.catalog.RootfsItem
import io.zerotermux.next.catalog.SkippedItem
import io.zerotermux.next.environment.RuntimeKind
import io.zerotermux.next.plugins.LocalizedText
import io.zerotermux.next.plugins.data.ManifestResult
import io.zerotermux.next.plugins.data.compareVersions
import io.zerotermux.next.plugins.data.parsePluginManifest

/**
 * catalog.json and catalog.json.sig at the root of the download site (doc/runtime.md, Download
 * site and catalog). The signature is verified before anything is parsed; the last verified copy
 * is kept in a cache directory that the caller may fall back to explicitly. Downloading itself is
 * the downloader's job; this object only handles format, verification, parsing and the cache.
 */
internal object CatalogStore {

    /**
     * The catalog's ECDSA P-256 public key as X.509 SubjectPublicKeyInfo in Base64, used to verify
     * catalog.json.sig. Placeholder until the maintainers generate the official key pair and
     * replace this string with the new public key's Base64; the private key stays with them.
     */
    internal const val PUBLIC_KEY =
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEB1T534SYPqClwq1ZBP3/VHuziTu7AeNfRfeeKQBGc9VC2CQ3mbOIBtDtuiUFLh+52qltJKavGm1CgJJzi8tRaQ=="

    const val CATALOG_FILE = "catalog.json"
    const val SIGNATURE_FILE = "catalog.json.sig"
    private const val MAX_CATALOG_BYTES = 4 shl 20

    /** Files larger than this must carry per-block checksums. */
    private const val CHUNK_THRESHOLD = 16L * 1024 * 1024

    /** Catalog names of the runtime backends, as doc/runtime.md lists them. */
    private val CATALOG_RUNTIMES = mapOf(
        "avf" to RuntimeKind.Avf,
        "proot" to RuntimeKind.PRoot,
        "chroot-ng" to RuntimeKind.ChrootNg,
        "chroot" to RuntimeKind.Chroot,
        "termux" to RuntimeKind.Termux,
    )
    private val SHA256_HEX = Regex("[0-9a-fA-F]{64}")

    /** ECDSA P-256 / SHA-256 over the raw catalog.json bytes; the signature is DER, Base64 encoded. */
    fun verifySignature(catalogBytes: ByteArray, signatureBase64: String, publicKeyBase64: String = PUBLIC_KEY): Boolean =
        runCatching {
            val key = KeyFactory.getInstance("EC").generatePublic(
                X509EncodedKeySpec(Base64.getMimeDecoder().decode(publicKeyBase64.trim())),
            )
            Signature.getInstance("SHA256withECDSA").run {
                initVerify(key)
                update(catalogBytes)
                verify(Base64.getMimeDecoder().decode(signatureBase64.trim()))
            }
        }.getOrDefault(false)

    /**
     * Parses catalog.json. Entries that fail validation are skipped and listed in
     * [Catalog.skipped] with the reason; broken JSON or a schema other than 1 fails the whole
     * catalog. Plugin manifests go through the plugin manifest parser; entries it rejects, or
     * whose manifest id or version differs from the entry's, are skipped.
     */
    fun parse(catalogBytes: ByteArray): Catalog? {
        val root = runCatching { JSONObject(String(catalogBytes, Charsets.UTF_8)) }.getOrNull() ?: return null
        val schema = root.opt("schema")
        if (!isSchemaOne(schema)) return null
        val generatedAtRaw = root.opt("generatedAt")
        val generatedAt = if (generatedAtRaw == null || generatedAtRaw == JSONObject.NULL) {
            0L
        } else {
            jsonLong(generatedAtRaw)?.takeIf { it >= 0 } ?: return null
        }
        val items = root.optJSONArray("items") ?: return null
        val parsed = mutableListOf<CatalogItem>()
        val skipped = mutableListOf<SkippedItem>()
        for (position in 0 until items.length()) {
            val item = items.opt(position)
            if (item !is JSONObject) {
                skipped += SkippedItem(position, null, "not an object")
                continue
            }
            parseItem(item, position, skipped)?.let { parsed += it }
        }
        return Catalog(schema = 1, generatedAt = generatedAt, items = parsed, skipped = skipped)
    }

    /**
     * Stores the verified catalog bytes and signature in [cacheDir]. The signature is checked
     * again here so a cache can never hold bytes that were not verified; unverified data is
     * never written.
     */
    fun writeCache(
        cacheDir: File,
        catalogBytes: ByteArray,
        signatureBase64: String,
        publicKeyBase64: String = PUBLIC_KEY,
    ): Boolean {
        if (!verifySignature(catalogBytes, signatureBase64, publicKeyBase64)) return false
        return runCatching {
            cacheDir.mkdirs()
            File(cacheDir, CATALOG_FILE).writeBytes(catalogBytes)
            File(cacheDir, SIGNATURE_FILE).writeText(signatureBase64)
        }.isSuccess
    }

    /**
     * The last catalog [writeCache] verified and stored, or null when there is none or it no
     * longer verifies. The signature is checked again on every read so a damaged or tampered
     * cache file is never trusted.
     */
    fun readCache(cacheDir: File, publicKeyBase64: String = PUBLIC_KEY): CachedCatalog? {
        val catalogFile = File(cacheDir, CATALOG_FILE)
        val signatureFile = File(cacheDir, SIGNATURE_FILE)
        if (!catalogFile.isFile || !signatureFile.isFile) return null
        if (catalogFile.length() > MAX_CATALOG_BYTES || signatureFile.length() > MAX_CATALOG_BYTES) return null
        val catalogBytes = runCatching { catalogFile.readBytes() }.getOrNull() ?: return null
        val signature = runCatching { signatureFile.readText(Charsets.UTF_8) }.getOrNull() ?: return null
        if (!verifySignature(catalogBytes, signature, publicKeyBase64)) return null
        val catalog = parse(catalogBytes) ?: return null
        return CachedCatalog(catalog, catalogFile.lastModified())
    }

    /** Plugin items whose version is newer than the installed one; uninstalled plugins are not updates. */
    fun availableUpdates(items: List<CatalogItem>, installed: Map<String, String>): List<PluginItem> =
        items.filterIsInstance<PluginItem>().filter { item ->
            val current = installed[item.id] ?: return@filter false
            compareVersions(item.version, current) > 0
        }

    private fun parseItem(item: JSONObject, position: Int, skipped: MutableList<SkippedItem>): CatalogItem? {
        val reject: (String) -> CatalogItem? = { reason ->
            skipped += SkippedItem(position, (item.opt("id") as? String)?.takeIf { it.isNotBlank() }, reason)
            null
        }
        val kind = item.opt("kind")
        if (kind != "plugin" && kind != "rootfs") return reject("invalid kind")
        val id = item.nonBlank("id") ?: return reject("invalid id")
        val origin = when (item.opt("origin")) {
            "official" -> CatalogOrigin.Official
            "community" -> CatalogOrigin.Community
            else -> return reject("invalid origin")
        }
        val version = item.nonBlank("version") ?: return reject("invalid version")
        val url = item.nonBlank("url")?.takeIf(::isCatalogUrl) ?: return reject("invalid url")
        val sha256 = (item.opt("sha256") as? String)?.trim()?.lowercase()
            ?.takeIf { SHA256_HEX.matches(it) } ?: return reject("invalid sha256")
        val size = jsonLong(item.opt("size"))?.takeIf { it >= 0 } ?: return reject("invalid size")
        val chunksValue = item.opt("chunks")
        val chunks: CatalogChunks?
        if (chunksValue == null || chunksValue == JSONObject.NULL) {
            if (size > CHUNK_THRESHOLD) return reject("missing chunks")
            chunks = null
        } else {
            val parsed = parseChunks(chunksValue) ?: return reject("invalid chunks")
            val expected = size / parsed.chunkSize + if (size % parsed.chunkSize == 0L) 0L else 1L
            if (parsed.sha256.size.toLong() != expected) return reject("chunk count mismatch")
            chunks = parsed
        }
        val sharedBy: String?
        val publishedAt: Long?
        if (origin == CatalogOrigin.Community) {
            sharedBy = item.nonBlank("sharedBy") ?: return reject("invalid sharedBy")
            publishedAt = jsonLong(item.opt("publishedAt"))?.takeIf { it >= 0 }
                ?: return reject("invalid publishedAt")
        } else {
            sharedBy = null
            publishedAt = null
        }
        val runtimes: Set<RuntimeKind>? = if (item.isNull("runtimes")) {
            null
        } else {
            val names = readStringList(item, "runtimes") ?: return reject("invalid runtimes")
            // Backends this version of the app does not have are ignored; an item that names only
            // such backends cannot run here at all.
            names.mapNotNull { CATALOG_RUNTIMES[it] }.toSet().ifEmpty { return reject("no supported runtime") }
        }
        return if (kind == "plugin") {
            parsePluginItem(item, id, origin, version, url, sha256, size, chunks, sharedBy, publishedAt, runtimes, reject)
        } else {
            parseRootfsItem(item, id, origin, version, url, sha256, size, chunks, sharedBy, publishedAt, runtimes, reject)
        }
    }

    private fun parsePluginItem(
        item: JSONObject,
        id: String,
        origin: CatalogOrigin,
        version: String,
        url: String,
        sha256: String,
        size: Long,
        chunks: CatalogChunks?,
        sharedBy: String?,
        publishedAt: Long?,
        runtimes: Set<RuntimeKind>?,
        reject: (String) -> CatalogItem?,
    ): CatalogItem? {
        val manifestJson = item.opt("manifest") as? JSONObject ?: return reject("invalid manifest")
        val manifest = when (val result = parsePluginManifest(manifestJson.toString())) {
            is ManifestResult.Success -> result.manifest
            is ManifestResult.Failure -> return reject("invalid manifest")
        }
        if (manifest.id != id) return reject("manifest id mismatch")
        if (manifest.version != version) return reject("manifest version mismatch")
        val developerVerified = item.opt("developerVerified") as? Boolean
            ?: return reject("invalid developerVerified")
        val installs = jsonLong(item.opt("installs"))?.takeIf { it >= 0 }
            ?: return reject("invalid installs")
        return PluginItem(
            id = id, origin = origin, version = version, url = url, sha256 = sha256, size = size,
            chunks = chunks, sharedBy = sharedBy, publishedAt = publishedAt, runtimes = runtimes,
            manifest = manifest, developerVerified = developerVerified, installs = installs,
        )
    }

    private fun parseRootfsItem(
        item: JSONObject,
        id: String,
        origin: CatalogOrigin,
        version: String,
        url: String,
        sha256: String,
        size: Long,
        chunks: CatalogChunks?,
        sharedBy: String?,
        publishedAt: Long?,
        runtimes: Set<RuntimeKind>?,
        reject: (String) -> CatalogItem?,
    ): CatalogItem? {
        val name = readCatalogText(item, "name") ?: return reject("invalid name")
        val summary = readCatalogText(item, "summary") ?: return reject("invalid summary")
        val distribution = item.nonBlank("distribution") ?: return reject("invalid distribution")
        val release = item.nonBlank("release") ?: return reject("invalid release")
        val arch = readStringList(item, "arch") ?: return reject("invalid arch")
        val format = when (item.opt("format")) {
            "zerotermux-backup" -> RootfsFormat.ZerotermuxBackup
            "zerotermux-rootfs" -> RootfsFormat.ZerotermuxRootfs
            "rootfs-tar" -> RootfsFormat.RootfsTar
            else -> return reject("invalid format")
        }
        val compression = item.nonBlank("compression") ?: return reject("invalid compression")
        val installedSize = jsonLong(item.opt("installedSize"))?.takeIf { it >= 0 }
            ?: return reject("invalid installedSize")
        return RootfsItem(
            id = id, origin = origin, version = version, url = url, sha256 = sha256, size = size,
            chunks = chunks, sharedBy = sharedBy, publishedAt = publishedAt, runtimes = runtimes,
            name = name, summary = summary, distribution = distribution, release = release,
            arch = arch, format = format, compression = compression, installedSize = installedSize,
        )
    }

    /**
     * The chunks object with its structure validated; the block count is checked by the caller
     * against the item size.
     */
    private fun parseChunks(value: Any?): CatalogChunks? {
        val chunks = value as? JSONObject ?: return null
        val chunkSize = jsonLong(chunks.opt("chunkSize"))?.takeIf { it > 0 } ?: return null
        val hashes = chunks.opt("sha256") as? JSONArray ?: return null
        val list = mutableListOf<String>()
        for (i in 0 until hashes.length()) {
            val hash = (hashes.opt(i) as? String)?.trim()?.lowercase()
            if (hash == null || !SHA256_HEX.matches(hash)) return null
            list += hash
        }
        return CatalogChunks(chunkSize, list)
    }

    /** Catalog text carries both languages; the plugin manifest's own rules are looser. */
    private fun readCatalogText(item: JSONObject, key: String): LocalizedText? {
        val value = item.opt(key) as? JSONObject ?: return null
        val en = value.opt("en") as? String
        val zh = value.opt("zh") as? String
        if (en.isNullOrBlank() || zh.isNullOrBlank()) return null
        return LocalizedText(en, zh)
    }

    private fun readStringList(item: JSONObject, key: String): List<String>? {
        val array = item.opt(key) as? JSONArray ?: return null
        if (array.length() == 0) return null
        val list = mutableListOf<String>()
        for (i in 0 until array.length()) {
            val value = array.opt(i) as? String
            if (value.isNullOrBlank()) return null
            list += value
        }
        return list
    }

    private fun JSONObject.nonBlank(key: String): String? =
        (opt(key) as? String)?.takeIf { it.isNotBlank() }

    /**
     * Integral JSON numbers that fit a Long; a fractional, non-numeric, or out-of-range value
     * is not a size or a time. org.json only produces BigInteger past the Long range, and such
     * values are rejected here anyway.
     */
    private fun jsonLong(value: Any?): Long? = when (value) {
        is Int -> value.toLong()
        is Long -> value
        else -> null
    }

    private fun isSchemaOne(value: Any?): Boolean = when (value) {
        is Int -> value == 1
        is Long -> value == 1L
        else -> false
    }

    /** Site-relative paths and full https URLs are allowed; other schemes and //host are not. */
    private fun isCatalogUrl(url: String): Boolean = try {
        val uri = URI(url)
        when (uri.scheme?.lowercase()) {
            null -> uri.host == null && !uri.path.isNullOrBlank()
            "https" -> !uri.host.isNullOrBlank()
            else -> false
        }
    } catch (e: Exception) {
        false
    }
}
