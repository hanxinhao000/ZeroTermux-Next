package dev.zerotermux.catalog

import java.io.File
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import dev.zerotermux.catalog.data.CatalogStore
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PluginContributions
import dev.zerotermux.plugins.PluginManifest
import dev.zerotermux.plugins.PluginRequires

class CatalogTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val keyPair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp384r1"))
    }.generateKeyPair()

    private val publicKeyBase64 = Base64.getEncoder().encodeToString(keyPair.public.encoded)

    private fun sign(data: ByteArray): String {
        val signature = Signature.getInstance("SHA384withECDSA")
        signature.initSign(keyPair.private)
        signature.update(data)
        return Base64.getEncoder().encodeToString(signature.sign())
    }

    private fun catalogBytes(vararg items: Any, schema: Any = 1, generatedAt: Any = 1700000000L): ByteArray {
        val itemsArray = JSONArray()
        items.forEach { itemsArray.put(it) }
        return JSONObject()
            .put("schema", schema)
            .put("generatedAt", generatedAt)
            .put("items", itemsArray)
            .toString()
            .toByteArray()
    }

    private fun parse(bytes: ByteArray) = CatalogStore.parse(bytes)

    private fun pluginManifestJson(id: String = "dev.example.plugin", version: String = "1.0.0") = """
        {"schema":2,"id":"$id","version":"$version","minAppVersion":1,
         "name":{"en":"Test plugin","zh":"测试插件"},"summary":{"en":"Summary","zh":"简介"},
         "description":{"en":"Description","zh":"描述"},"developer":"tester","license":"MIT",
         "source":"https://example.com/source"}
    """.trimIndent()

    private fun basePluginItem(): JSONObject = JSONObject()
        .put("kind", "plugin")
        .put("id", "dev.example.plugin")
        .put("origin", "official")
        .put("version", "1.0.0")
        .put("url", "plugins/dev.example.plugin.ztplugin")
        .put("sha256", "A".repeat(64))
        .put("size", 1234)
        .put("manifest", JSONObject(pluginManifestJson()))
        .put("developerVerified", true)
        .put("installs", 42)

    private fun baseRootfsItem(): JSONObject = JSONObject()
        .put("kind", "rootfs")
        .put("id", "debian-trixie-arm64")
        .put("origin", "official")
        .put("version", "2026.12.06")
        .put("url", "rootfs/debian-trixie-arm64.tar.xz")
        .put("sha256", "b".repeat(64))
        .put("size", 20L * 1024 * 1024)
        .put("chunks", JSONObject()
            .put("chunkSize", 4L * 1024 * 1024)
            .put("sha256", JSONArray(List(5) { "c".repeat(64) })))
        .put("name", JSONObject().put("en", "Debian 13").put("zh", "Debian 13"))
        .put("summary", JSONObject().put("en", "Debian rootfs").put("zh", "Debian 根文件系统"))
        .put("distribution", "debian")
        .put("release", "trixie")
        .put("arch", JSONArray(listOf("arm64-v8a")))
        .put("format", "zerotermux-rootfs")
        .put("compression", "xz")
        .put("installedSize", 800_000_000L)

    @Test
    fun signatureVerifiesAndRejectsTampering() {
        val catalog = "catalog".toByteArray()
        val signature = sign(catalog)
        assertTrue(CatalogStore.verifySignature(catalog, signature, publicKeyBase64))

        val tampered = catalog.copyOf().also { it[it.lastIndex] = (it[it.lastIndex] + 1).toByte() }
        assertFalse(CatalogStore.verifySignature(tampered, signature, publicKeyBase64))
    }

    @Test
    fun signatureRejectsWrongKeyAndMalformedInput() {
        val catalog = "catalog".toByteArray()
        val signature = sign(catalog)
        val otherKeyPair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp384r1"))
        }.generateKeyPair()
        val otherPublicKey = Base64.getEncoder().encodeToString(otherKeyPair.public.encoded)

        assertFalse(CatalogStore.verifySignature(catalog, signature, otherPublicKey))
        assertFalse(CatalogStore.verifySignature(catalog, "not base64!!!", publicKeyBase64))
        assertFalse(CatalogStore.verifySignature(catalog, "", publicKeyBase64))
        assertFalse(CatalogStore.verifySignature(catalog, signature, "not a key"))
    }

    @Test
    fun signatureRejectsP256KeysAndSha256Signatures() {
        val catalog = "catalog".toByteArray()

        fun signWith(keyPair: java.security.KeyPair, algorithm: String): String =
            Signature.getInstance(algorithm).run {
                initSign(keyPair.private)
                update(catalog)
                Base64.getEncoder().encodeToString(sign())
            }

        // The retired P-256 scheme end to end: its own key and signature verify nowhere.
        val p256 = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val p256Public = Base64.getEncoder().encodeToString(p256.public.encoded)
        val p256Signature = signWith(p256, "SHA256withECDSA")
        assertFalse(CatalogStore.verifySignature(catalog, p256Signature, p256Public))
        assertFalse(CatalogStore.verifySignature(catalog, p256Signature, publicKeyBase64))

        // A P-384 key with the old SHA-256 signature algorithm is refused too.
        val sha256Signature = signWith(keyPair, "SHA256withECDSA")
        assertFalse(CatalogStore.verifySignature(catalog, sha256Signature, publicKeyBase64))
    }

    @Test
    fun parseReadsPluginAndRootfsItems() {
        val communityPlugin = basePluginItem()
            .put("origin", "community")
            .put("sharedBy", "alice")
            .put("publishedAt", 1700000000L)
        val catalog = parse(catalogBytes(communityPlugin, baseRootfsItem().put("recommended", true)))

        assertEquals(1, catalog?.schema)
        assertEquals(1700000000L, catalog?.generatedAt)
        assertEquals(2, catalog?.items?.size)
        assertEquals(0, catalog?.skipped?.size)

        val plugin = catalog?.items?.get(0) as PluginItem
        assertEquals("dev.example.plugin", plugin.id)
        assertEquals(CatalogOrigin.Community, plugin.origin)
        assertEquals("1.0.0", plugin.version)
        assertEquals("plugins/dev.example.plugin.ztplugin", plugin.url)
        assertEquals("a".repeat(64), plugin.sha256)
        assertEquals(1234L, plugin.size)
        assertNull(plugin.chunks)
        assertEquals("alice", plugin.sharedBy)
        assertEquals(1700000000L, plugin.publishedAt)
        assertEquals("dev.example.plugin", plugin.manifest.id)
        assertTrue(plugin.developerVerified)
        assertEquals(42L, plugin.installs)

        val rootfs = catalog?.items?.get(1) as RootfsItem
        assertEquals("debian-trixie-arm64", rootfs.id)
        assertEquals(CatalogOrigin.Official, rootfs.origin)
        assertNull(rootfs.sharedBy)
        assertNull(rootfs.publishedAt)
        assertEquals(LocalizedText(mapOf("en" to "Debian 13", "zh" to "Debian 13")), rootfs.name)
        assertEquals("debian", rootfs.distribution)
        assertEquals("trixie", rootfs.release)
        assertEquals(listOf("arm64-v8a"), rootfs.arch)
        assertEquals(RootfsFormat.ZerotermuxRootfs, rootfs.format)
        assertEquals("xz", rootfs.compression)
        assertEquals(800_000_000L, rootfs.installedSize)
        assertTrue(rootfs.recommended)
        val chunks = rootfs.chunks
        assertEquals(4L * 1024 * 1024, chunks?.chunkSize)
        assertEquals(5, chunks?.sha256?.size)
    }

    @Test
    fun parseSkipsBadEntriesWithReasons() {
        val badManifest = JSONObject("""{"schema":2,"id":"dev.example.plugin"}""")
        val mismatchedId = JSONObject(pluginManifestJson(id = "dev.other.plugin"))
        val mismatchedVersion = JSONObject(pluginManifestJson(version = "2.0.0"))

        fun plugin(block: JSONObject.() -> Unit): JSONObject = basePluginItem().apply(block)
        fun rootfs(block: JSONObject.() -> Unit): JSONObject = baseRootfsItem().apply(block)

        val items = listOf<Any>(
            "just a string",
            plugin { put("kind", "tool") },
            plugin { remove("id") },
            plugin { put("origin", "crowd") },
            plugin { remove("version") },
            plugin { put("url", "ftp://example.com/x.ztplugin") },
            plugin { put("sha256", "xyz") },
            plugin { put("size", "big") },
            plugin { put("size", -1) },
            plugin {
                put("size", 200)
                put("chunks", JSONObject().put("chunkSize", 100).put("sha256", JSONArray(listOf("a".repeat(64)))))
            },
            plugin {
                put("size", 200)
                put("chunks", JSONObject().put("chunkSize", 100).put("sha256", JSONArray(listOf("not-hex"))))
            },
            plugin { put("size", 17L * 1024 * 1024) },
            plugin { put("origin", "community") },
            plugin { put("origin", "community").put("sharedBy", "alice") },
            plugin { put("manifest", "not an object") },
            plugin { put("manifest", badManifest) },
            plugin { put("manifest", mismatchedId) },
            plugin { put("manifest", mismatchedVersion) },
            plugin { put("developerVerified", "yes") },
            plugin { put("installs", "many") },
            rootfs {
                put("name", JSONObject().put("en", "Only English"))
            },
            rootfs {
                put("summary", JSONObject().put("zh", "只有中文"))
            },
            rootfs { put("arch", JSONArray(listOf("arm64-v8a", ""))) },
            rootfs { put("format", "iso") },
            rootfs { put("installedSize", "huge") },
            basePluginItem(),
            baseRootfsItem(),
        )

        val catalog = parse(catalogBytes(*items.toTypedArray()))

        assertEquals(
            listOf(
                "not an object",
                "invalid kind",
                "invalid id",
                "invalid origin",
                "invalid version",
                "invalid url",
                "invalid sha256",
                "invalid size",
                "invalid size",
                "chunk count mismatch",
                "invalid chunks",
                "missing chunks",
                "invalid sharedBy",
                "invalid publishedAt",
                "invalid manifest",
                "invalid manifest",
                "manifest id mismatch",
                "manifest version mismatch",
                "invalid developerVerified",
                "invalid installs",
                "invalid name",
                "invalid summary",
                "invalid arch",
                "invalid format",
                "invalid installedSize",
            ),
            catalog?.skipped?.map { it.reason },
        )
        assertEquals((0 until 25).toList(), catalog?.skipped?.map { it.position })
        assertEquals(listOf("dev.example.plugin", "debian-trixie-arm64"), catalog?.items?.map { it.id })
        assertNull(catalog?.skipped?.get(0)?.id)
        assertNull(catalog?.skipped?.get(2)?.id)
        assertEquals("dev.example.plugin", catalog?.skipped?.get(1)?.id)
    }

    @Test
    fun runtimesDefaultToAllAndUnknownBackendsAreIgnored() {
        val declared = baseRootfsItem().put("id", "declared").put("runtimes", JSONArray(listOf("proot", "future-engine")))
        val onlyUnknown = baseRootfsItem().put("id", "unknown").put("runtimes", JSONArray(listOf("future-engine")))
        val empty = baseRootfsItem().put("id", "empty").put("runtimes", JSONArray())
        val catalog = parse(catalogBytes(baseRootfsItem(), declared, onlyUnknown, empty))

        assertNull(catalog?.items?.get(0)?.runtimes)
        assertEquals(setOf(RuntimeKind.PRoot), catalog?.items?.get(1)?.runtimes)
        assertEquals(2, catalog?.items?.size)
        assertEquals(
            listOf("no supported runtime", "invalid runtimes"),
            catalog?.skipped?.map { it.reason },
        )
    }

    @Test
    fun parseFailsOnWrongSchemaOrBrokenJson() {
        fun parse(text: String) = CatalogStore.parse(text.toByteArray())
        assertNull(parse("""{"schema":2,"generatedAt":1,"items":[]}"""))
        assertNull(parse("""{"generatedAt":1,"items":[]}"""))
        assertNull(parse("""{"schema":"1","items":[]}"""))
        assertNull(parse("""{"schema":1.5,"items":[]}"""))
        assertNull(parse("""{"schema":1}"""))
        assertNull(parse("""{"schema":1,"items":{}}"""))
        assertNull(parse("""{"schema":1,"generatedAt":"soon","items":[]}"""))
        assertNull(parse("not json at all"))
        assertNull(parse(""))
    }

    @Test
    fun parseRequiresGeneratedAt() {
        // Rollback protection has no baseline without a timestamp, so a catalog missing
        // generatedAt — or carrying a null, fractional or negative one — is rejected whole.
        assertNull(CatalogStore.parse("""{"schema":1,"items":[]}""".toByteArray()))
        assertNull(CatalogStore.parse("""{"schema":1,"generatedAt":null,"items":[]}""".toByteArray()))
        assertNull(CatalogStore.parse("""{"schema":1,"generatedAt":"soon","items":[]}""".toByteArray()))
        assertNull(CatalogStore.parse("""{"schema":1,"generatedAt":-5,"items":[]}""".toByteArray()))
        assertNull(CatalogStore.parse("""{"schema":1,"generatedAt":1.5,"items":[]}""".toByteArray()))

        val empty = CatalogStore.parse("""{"schema":1,"generatedAt":0,"items":[]}""".toByteArray())
        assertEquals(0L, empty?.generatedAt)
        assertEquals(0, empty?.items?.size)
        assertEquals(0, empty?.skipped?.size)
    }

    @Test
    fun itemUrlsMustBeFetchableByTheDownloader() {
        // CatalogStore.isCatalogUrl and the installers share parseDownloadUrl, so these
        // cases pin the contract from both ends: an accepted url must resolve at download
        // time, and the shapes the downloader rejects never reach it.
        fun pluginWith(url: String) = parse(catalogBytes(basePluginItem().put("url", url)))

        // Site-relative paths and full https addresses are accepted, case-insensitively.
        for (url in listOf(
            "plugins/dev.example.plugin.ztplugin",
            "plugins/dev.example.plugin.ztplugin?mirror=1",
            "HTTPS://Example.com/x.ztplugin",
            "https://example.com:8443/a/b.ztplugin",
        )) {
            val catalog = pluginWith(url)
            assertEquals(url, catalog?.items?.single()?.url)
            assertEquals(0, catalog?.skipped?.size)
        }

        // Everything the old validator accepted but the downloader could not fetch —
        // and the reverse — is now rejected while parsing.
        for (url in listOf(
            "/plugins/dev.example.plugin.ztplugin",
            "//example.com/x.ztplugin",
            "https://example.com",
            "https://example.com/",
            "http://example.com/x.ztplugin",
            "ftp://example.com/x.ztplugin",
            "not a url",
        )) {
            val catalog = pluginWith(url)
            assertEquals(emptyList<Any>(), catalog?.items)
            assertEquals("invalid url", catalog?.skipped?.single()?.reason)
        }
    }

    @Test
    fun cacheRoundTripsAndRejectsTampering() {
        val dir = temporaryFolder.newFolder("cache")
        assertNull(CatalogStore.readCache(dir, publicKeyBase64))

        val bytes = catalogBytes(basePluginItem())
        assertTrue(CatalogStore.writeCache(dir, bytes, sign(bytes), publicKeyBase64))

        val cached = CatalogStore.readCache(dir, publicKeyBase64)
        assertEquals(1, cached?.catalog?.items?.size)
        assertEquals("dev.example.plugin", cached?.catalog?.items?.first()?.id)
        assertTrue((cached?.writtenAt ?: 0L) > 0L)

        // A leftover temp file from an interrupted write is ignored.
        File(dir, "${CatalogStore.CACHE_FILE}.tmp").writeBytes(ByteArray(64) { 3 })
        assertEquals(1, CatalogStore.readCache(dir, publicKeyBase64)?.catalog?.items?.size)

        // Damage inside the catalog payload: the signature no longer verifies.
        val file = File(dir, CatalogStore.CACHE_FILE)
        val tampered = file.readBytes().also { it[it.lastIndex] = (it[it.lastIndex] + 1).toByte() }
        file.writeBytes(tampered)
        assertNull(CatalogStore.readCache(dir, publicKeyBase64))

        // Damage inside the signature line fails the same way.
        file.writeBytes(catalogRecord(bytes, "AAAA"))
        assertNull(CatalogStore.readCache(dir, publicKeyBase64))
    }

    /** A cache record as writeCache lays it out: signature line, then catalog bytes. */
    private fun catalogRecord(catalog: ByteArray, signature: String): ByteArray =
        (signature.toByteArray(Charsets.UTF_8) + byteArrayOf('\n'.code.toByte()) + catalog)

    @Test
    fun cacheIgnoresTheOldTwoFileLayoutAndOversizedRecords() {
        val dir = temporaryFolder.newFolder("cache-old")
        val bytes = catalogBytes(basePluginItem())
        // The previous layout stored catalog.json and catalog.json.sig separately; it is
        // not read anymore — the next refresh simply writes the new record.
        File(dir, CatalogStore.CATALOG_FILE).writeBytes(bytes)
        File(dir, CatalogStore.SIGNATURE_FILE).writeText(sign(bytes))
        assertNull(CatalogStore.readCache(dir, publicKeyBase64))

        val huge = ByteArray(CatalogStore.MAX_CATALOG_BYTES + 1) { 'x'.code.toByte() }
        assertFalse(CatalogStore.writeCache(dir, huge, sign(huge), publicKeyBase64))
        File(dir, CatalogStore.CACHE_FILE).writeBytes(huge)
        assertNull(CatalogStore.readCache(dir, publicKeyBase64))
    }

    @Test
    fun writeCacheRefusesUnverifiedData() {
        val dir = temporaryFolder.newFolder("cache2")
        val bytes = catalogBytes(basePluginItem())
        val otherKeyPair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp384r1"))
        }.generateKeyPair()
        val signature = Signature.getInstance("SHA384withECDSA").run {
            initSign(otherKeyPair.private)
            update(bytes)
            Base64.getEncoder().encodeToString(sign())
        }
        assertFalse(CatalogStore.writeCache(dir, bytes, signature, publicKeyBase64))
        assertFalse(File(dir, CatalogStore.CACHE_FILE).exists())
    }

    private fun manifest(id: String, version: String) = PluginManifest(
        id = id,
        version = version,
        minAppVersion = 1,
        name = LocalizedText(mapOf("en" to "Test")),
        summary = LocalizedText(mapOf("en" to "Test")),
        description = LocalizedText(mapOf("en" to "Test")),
        developer = "tester",
        license = "MIT",
        sourceUrl = "https://example.com/source",
        environments = null,
        capabilities = emptySet(),
        requires = PluginRequires(),
        contributions = PluginContributions(),
    )

    private fun pluginItem(id: String, version: String) = PluginItem(
        id = id,
        origin = CatalogOrigin.Official,
        version = version,
        url = "https://example.com/$id.ztplugin",
        sha256 = "a".repeat(64),
        size = 1,
        chunks = null,
        sharedBy = null,
        publishedAt = null,
        runtimes = null,
        manifest = manifest(id, version),
        developerVerified = false,
        installs = 0,
    )

    @Test
    fun availableUpdatesReportsOnlyNewerVersions() {
        val items = listOf(
            pluginItem("dev.example.a", "1.10.0"),
            pluginItem("dev.example.b", "1.2.0"),
            pluginItem("dev.example.c", "1.2.1-rc.1"),
            pluginItem("dev.example.d", "2.0.0-alpha"),
            pluginItem("dev.example.e", "0.9.0"),
            pluginItem("dev.example.f", "1.2.1-rc.1"),
            baseRootfsItem().let { CatalogStore.parse(catalogBytes(it))!!.items.single() },
        )
        val installed = mapOf(
            "dev.example.a" to "1.9.9",
            "dev.example.b" to "1.2.0",
            "dev.example.c" to "1.2.1",
            "dev.example.e" to "1.0.0",
            "dev.example.f" to "1.2.0",
        )

        val updates = CatalogStore.availableUpdates(items, installed)

        // 1.10.0 is newer than 1.9.9 numerically; 1.2.1-rc.1 is newer than 1.2.0 but older than
        // the installed 1.2.1 release; uninstalled plugins, older versions and rootfs items
        // produce no update.
        assertEquals(listOf("dev.example.a", "dev.example.f"), updates.map { it.id })
    }
}
