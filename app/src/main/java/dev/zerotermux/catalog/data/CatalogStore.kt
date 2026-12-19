package dev.zerotermux.catalog.data

import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import dev.zerotermux.BuildConfig
import dev.zerotermux.catalog.AppRelease
import dev.zerotermux.catalog.BootstrapItem
import dev.zerotermux.catalog.Catalog
import dev.zerotermux.catalog.CatalogChunks
import dev.zerotermux.catalog.CatalogItem
import dev.zerotermux.catalog.CatalogOrigin
import dev.zerotermux.catalog.CachedCatalog
import dev.zerotermux.catalog.PluginItem
import dev.zerotermux.catalog.RootfsFormat
import dev.zerotermux.catalog.RootfsItem
import dev.zerotermux.catalog.SkippedItem
import dev.zerotermux.common.PathIcon
import dev.zerotermux.download.DownloadUrl
import dev.zerotermux.download.parseDownloadUrl
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.data.ManifestResult
import dev.zerotermux.plugins.compareVersions
import dev.zerotermux.plugins.data.readPluginManifest

/**
 * catalog.json and catalog.json.sig at the root of the download site (doc/runtime.md, Download
 * site and catalog). The signature is verified before anything is parsed; the last verified copy
 * is kept in a cache directory that the caller may fall back to explicitly. Downloading itself is
 * the downloader's job; this object only handles format, verification, parsing and the cache.
 */
internal object CatalogStore {

    const val CATALOG_FILE = "catalog.json"
    const val SIGNATURE_FILE = "catalog.json.sig"

    /**
     * The on-device cache is a single record, signature line then catalog bytes, so a
     * reader never sees a catalog paired with another catalog's signature. The same cap
     * bounds the network fetch in CatalogRepository, so nothing retrievable is too big
     * to cache.
     */
    const val MAX_CATALOG_BYTES = 4 shl 20
    const val CACHE_FILE = "catalog.cache"
    const val BASELINE_FILE = "catalog.baseline"
    private const val MAX_SIGNATURE_BYTES = 1024
    private const val MAX_BASELINE_CHARS = 32

    /**
     * generatedAt may lead the device clock by at most this much; a stamp further ahead
     * reads as a maintainer-side clock or script error, and adopting it would pin the
     * rollback baseline past every real catalog.
     */
    private const val GENERATED_AT_MAX_FUTURE_SKEW_SECONDS = 24L * 60 * 60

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

    /**
     * ECDSA P-384 / SHA-384 over the raw catalog.json bytes; the signature is DER, Base64
     * encoded. Only a key on the secp384r1 curve verifies: the curve parameters are compared
     * by value, so a P-256 key or any other curve is refused before the signature is checked.
     */
    fun verifySignature(catalogBytes: ByteArray, signatureBase64: String, publicKeyBase64: String): Boolean =
        try {
            val key = KeyFactory.getInstance("EC").generatePublic(
                X509EncodedKeySpec(Base64.getMimeDecoder().decode(publicKeyBase64.trim())),
            ) as? ECPublicKey
            if (key == null || !isSecp384r1(key)) {
                false
            } else {
                Signature.getInstance("SHA384withECDSA").run {
                    initVerify(key)
                    update(catalogBytes)
                    verify(Base64.getMimeDecoder().decode(signatureBase64.trim()))
                }
            }
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: GeneralSecurityException) {
            false
        }

    /** secp384r1 (NIST P-384) domain parameters; a catalog key must match all of them. */
    private val P384_FIELD_P = BigInteger(
        "FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFE" +
            "FFFFFFFF0000000000000000FFFFFFFF",
        16,
    )
    private val P384_A = BigInteger(
        "FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFE" +
            "FFFFFFFF0000000000000000FFFFFFFC",
        16,
    )
    private val P384_B = BigInteger(
        "B3312FA7E23EE7E4988E056BE3F82D19181D9C6EFE814112" +
            "0314088F5013875AC656398D8A2ED19D2A85C8EDD3EC2AEF",
        16,
    )
    private val P384_GX = BigInteger(
        "AA87CA22BE8B05378EB1C71EF320AD746E1D3B628BA79B98" +
            "59F741E082542A385502F25DBF55296C3A545E3872760AB7",
        16,
    )
    private val P384_GY = BigInteger(
        "3617DE4A96262C6F5D9E98BF9292DC29F8F41DBD289A147C" +
            "E9DA3113B5F0B8C00A60B1CE1D7E819D7A431D7C90EA0E5F",
        16,
    )
    private val P384_ORDER = BigInteger(
        "FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF" +
            "C7634D81F4372DDF581A0DB248B0A77AECEC196ACCC52973",
        16,
    )

    private fun isSecp384r1(key: ECPublicKey): Boolean {
        val params = key.params ?: return false
        val field = params.curve.field as? ECFieldFp ?: return false
        val generator = params.generator
        // The cofactor is left out: the curve order equals the base-point order on
        // secp384r1, so it is fixed once p, a, b, order and the generator match. It is
        // also typed differently on Android (int) and the JDK (BigInteger).
        return field.fieldSize == 384 &&
            field.p == P384_FIELD_P &&
            params.curve.a == P384_A &&
            params.curve.b == P384_B &&
            params.order == P384_ORDER &&
            generator.affineX == P384_GX &&
            generator.affineY == P384_GY
    }

    /**
     * Parses catalog.json. Entries that fail validation are skipped and listed in
     * [Catalog.skipped] with the reason; broken JSON, a schema other than 1, or a missing,
     * invalid or far-future `generatedAt` fails the whole catalog. Plugin manifests go
     * through the plugin manifest parser; entries it rejects, or whose manifest id or
     * version differs from the entry's, are skipped.
     */
    fun parse(catalogBytes: ByteArray): Catalog? {
        val root = try {
            JSONObject(String(catalogBytes, Charsets.UTF_8))
        } catch (_: JSONException) {
            return null
        }
        val schema = root.opt("schema")
        if (!isSchemaOne(schema)) return null
        // Rollback protection needs a timestamp: a catalog without one is not trusted,
        // and one dated implausibly far ahead is rejected like a missing one.
        val generatedAt = jsonLong(root.opt("generatedAt"))
            ?.takeIf { it >= 0 && it <= latestPlausibleGeneratedAt() } ?: return null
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
        val app = parseAppRelease(root.opt("app"))
        return Catalog(schema = 1, generatedAt = generatedAt, items = parsed, skipped = skipped, app = app)
    }

    /**
     * Stores the verified catalog bytes and signature in [cacheDir] as one record —
     * signature line, then the catalog bytes — written through a sibling temp file so a
     * kill mid-write leaves the previous record or none, never a torn pair. The signature
     * is checked again here so a cache can never hold bytes that were not verified;
     * unverified data is never written.
     */
    fun writeCache(
        cacheDir: File,
        catalogBytes: ByteArray,
        signatureBase64: String,
        publicKeyBase64: String,
    ): Boolean {
        if (catalogBytes.size > MAX_CATALOG_BYTES) return false
        if (!verifySignature(catalogBytes, signatureBase64, publicKeyBase64)) return false
        // One line of standard Base64 keeps the record's first line unambiguous.
        val signature = try {
            Base64.getEncoder().encodeToString(
                Base64.getMimeDecoder().decode(signatureBase64.trim()),
            ).toByteArray(Charsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            return false
        }
        val record = signature + byteArrayOf('\n'.code.toByte()) + catalogBytes
        return writeFileAtomic(cacheDir, CACHE_FILE, record)
    }

    /**
     * The last catalog [writeCache] verified and stored, or null when there is none or it
     * no longer verifies. The signature is checked again on every read so a damaged or
     * tampered cache file is never trusted.
     */
    fun readCache(cacheDir: File, publicKeyBase64: String): CachedCatalog? {
        val file = File(cacheDir, CACHE_FILE)
        if (!file.isFile || file.length() > MAX_CATALOG_BYTES + MAX_SIGNATURE_BYTES) return null
        val record = try {
            file.readBytes()
        } catch (_: IOException) {
            return null
        }
        val separator = record.indexOf('\n'.code.toByte())
        if (separator <= 0 || separator > MAX_SIGNATURE_BYTES) return null
        val signature = String(record, 0, separator, Charsets.UTF_8)
        val catalogBytes = record.copyOfRange(separator + 1, record.size)
        if (catalogBytes.isEmpty() || catalogBytes.size > MAX_CATALOG_BYTES) return null
        if (!verifySignature(catalogBytes, signature, publicKeyBase64)) return null
        val catalog = parse(catalogBytes) ?: return null
        return CachedCatalog(catalog, file.lastModified())
    }

    /**
     * The newest `generatedAt` this device has accepted, in Unix seconds; 0 when nothing
     * was recorded. Kept in its own tiny file so losing the catalog cache itself does not
     * reset rollback protection. Unreadable content reads as 0 — the cache's own
     * `generatedAt` still guards the common case.
     */
    fun readBaseline(cacheDir: File): Long {
        val file = File(cacheDir, BASELINE_FILE)
        if (!file.isFile || file.length() > MAX_BASELINE_CHARS) return 0L
        val text = try {
            file.readText(Charsets.UTF_8)
        } catch (_: IOException) {
            return 0L
        }
        return text.trim().toLongOrNull()?.takeIf { it >= 0 } ?: 0L
    }

    /**
     * Records [generatedAt] as the newest accepted catalog time. Only ever moves forward:
     * an older value leaves the file untouched and reports success, since the baseline it
     * asks for is already in place.
     */
    fun writeBaseline(cacheDir: File, generatedAt: Long): Boolean {
        if (generatedAt < 0) return false
        if (generatedAt <= readBaseline(cacheDir)) return true
        return writeFileAtomic(cacheDir, BASELINE_FILE, generatedAt.toString().toByteArray(Charsets.UTF_8))
    }

    /** Writes [bytes] to [dir]/[name] atomically; readers see the old file or the new one. */
    private fun writeFileAtomic(dir: File, name: String, bytes: ByteArray): Boolean = try {
        dir.mkdirs()
        val temporary = File(dir, "$name.tmp")
        try {
            temporary.writeBytes(bytes)
            // A same-directory rename is atomic on Android's filesystems; a filesystem that
            // cannot do it fails the write rather than risking a torn cache.
            Files.move(
                temporary.toPath(),
                File(dir, name).toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
            true
        } finally {
            temporary.delete()
        }
    } catch (_: IOException) {
        false
    } catch (_: UnsupportedOperationException) {
        false
    }

    /** Plugin items whose version is newer than the installed one; uninstalled plugins are not updates. */
    fun availableUpdates(items: List<CatalogItem>, installed: Map<String, String>): List<PluginItem> =
        items.filterIsInstance<PluginItem>().filter { item ->
            val current = installed[item.id] ?: return@filter false
            compareVersions(item.version, current) > 0
        }

    /**
     * Parses the optional top-level `app` entry. Missing or invalid fields return null so the app
     * treats it as having no update while keeping the rest of the catalog usable.
     */
    private fun parseAppRelease(value: Any?): AppRelease? {
        val obj = value as? JSONObject ?: return null
        val versionName = obj.nonBlank("versionName") ?: return null
        val versionCode = jsonLong(obj.opt("versionCode"))?.takeIf { it > 0 } ?: return null
        val url = obj.nonBlank("url")?.takeIf(::isCatalogUrl) ?: return null
        val sizeBytes = jsonLong(obj.opt("sizeBytes"))?.takeIf { it > 0 } ?: return null
        val sha256 = (obj.opt("sha256") as? String)?.trim()?.lowercase()
            ?.takeIf { SHA256_HEX.matches(it) } ?: return null
        val publishedAt = jsonLong(obj.opt("publishedAt"))?.takeIf { it >= 0 } ?: return null
        val notesRaw = obj.opt("notes")
        val notes = if (notesRaw == null || notesRaw == JSONObject.NULL) {
            null
        } else {
            readCatalogText(obj, "notes") ?: return null
        }
        return AppRelease(
            versionName = versionName,
            versionCode = versionCode,
            url = url,
            sizeBytes = sizeBytes,
            sha256 = sha256,
            publishedAt = publishedAt,
            notes = notes,
        )
    }

    private fun parseItem(item: JSONObject, position: Int, skipped: MutableList<SkippedItem>): CatalogItem? {
        val reject: (String) -> CatalogItem? = { reason ->
            skipped += SkippedItem(position, (item.opt("id") as? String)?.takeIf { it.isNotBlank() }, reason)
            null
        }
        val kind = item.opt("kind")
        if (kind != "plugin" && kind != "rootfs" && kind != "bootstrap") return reject("invalid kind")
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
        return when (kind) {
            "plugin" -> parsePluginItem(item, id, origin, version, url, sha256, size, chunks, sharedBy, publishedAt, runtimes, reject)
            "rootfs" -> parseRootfsItem(item, id, origin, version, url, sha256, size, chunks, sharedBy, publishedAt, runtimes, reject)
            else -> BootstrapItem(
                id = id, origin = origin, version = version, url = url, sha256 = sha256,
                size = size, chunks = chunks, sharedBy = sharedBy, publishedAt = publishedAt,
                runtimes = runtimes,
            )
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
        val manifest = when (val result =
            readPluginManifest(manifestJson.toString(), BuildConfig.VERSION_CODE)) {
            is ManifestResult.Success -> result.manifest
            is ManifestResult.Failure, is ManifestResult.NewerAppRequired ->
                return reject("invalid manifest")
        }
        if (manifest.id != id) return reject("manifest id mismatch")
        if (manifest.version != version) return reject("manifest version mismatch")
        val developerVerified = item.opt("developerVerified") as? Boolean
            ?: return reject("invalid developerVerified")
        val installs = jsonLong(item.opt("installs"))?.takeIf { it >= 0 }
            ?: return reject("invalid installs")
        val icon = (item.opt("icon") as? String)?.let(PathIcon::parseOrNull)
        return PluginItem(
            id = id, origin = origin, version = version, url = url, sha256 = sha256, size = size,
            chunks = chunks, sharedBy = sharedBy, publishedAt = publishedAt, runtimes = runtimes,
            manifest = manifest, developerVerified = developerVerified, installs = installs,
            icon = icon,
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
            recommended = item.optBoolean("recommended", false),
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
        return LocalizedText(mapOf("en" to en, "zh" to zh))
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

    /** The furthest generatedAt [parse] accepts: the device clock plus the allowed skew. */
    private fun latestPlausibleGeneratedAt(): Long =
        System.currentTimeMillis() / 1000 + GENERATED_AT_MAX_FUTURE_SKEW_SECONDS

    /**
     * Catalog urls are site-relative paths or full https addresses; the shape check is
     * shared with the installers through [parseDownloadUrl], so an accepted url can never
     * be rejected or misread at download time. Absolute http stays out: catalog items must
     * not downgrade to plaintext.
     */
    private fun isCatalogUrl(url: String): Boolean = when (val parsed = parseDownloadUrl(url)) {
        is DownloadUrl.Absolute -> parsed.site.rootUrl.startsWith("https://", ignoreCase = true)
        is DownloadUrl.SitePath -> true
        null -> false
    }
}
