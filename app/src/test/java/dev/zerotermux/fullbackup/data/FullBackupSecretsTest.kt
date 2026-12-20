package dev.zerotermux.fullbackup.data

import java.io.IOException
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The secrets document: every location kind round-trips onto another device's key, and the
 * refusals (lost keys, moved data, unknown documents, failed writes) leave stored values alone.
 */
class FullBackupSecretsTest {
    /** One device's Keystore: a blob opens only under the key that sealed it. */
    private class FakeSealer(private val key: Int) : SecretSealer {
        val opened = mutableListOf<ByteArray>()
        val sealedInputs = mutableListOf<ByteArray>()
        var failSeal = false

        override fun seal(plain: ByteArray): ByteArray {
            if (failSeal) throw IllegalStateException("keystore unavailable")
            sealedInputs += plain
            return byteArrayOf(key.toByte()) + ByteArray(plain.size) { (plain[it].toInt() xor key).toByte() }
        }

        override fun open(sealed: ByteArray): ByteArray {
            require(sealed.isNotEmpty() && sealed[0] == key.toByte()) { "wrong key" }
            val plain = ByteArray(sealed.size - 1) { (sealed[it + 1].toInt() xor key).toByte() }
            opened += plain
            return plain
        }
    }

    private class FakeStore(initial: Map<String, String> = emptyMap()) : SecretStore {
        val values = LinkedHashMap(initial)
        var failCommit = false
        var commits = 0

        override fun keys() = values.keys.toSet()
        override fun get(key: String) = values[key]
        override fun commit(key: String, value: String): Boolean {
            if (failCommit) return false
            commits++
            values[key] = value
            return true
        }
    }

    private val oldDevice = FakeSealer(0x21)
    private val newDevice = FakeSealer(0x5A)

    /** org.json's own `similar` is hidden by the Android stub, so compare field by field. */
    private fun JSONObject.fields() = keys().asSequence().sorted().associateWith { opt(it).toString() }

    private fun b64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)
    private fun sealed(sealer: FakeSealer, text: String) = b64(sealer.seal(text.toByteArray()))
    private fun plainOf(sealer: FakeSealer, encoded: String) = String(sealer.open(Base64.getDecoder().decode(encoded)))

    private val whole = SecretLocation("ai", "alias.ai", KeyMatch.Exact("api_key"))
    private val array = SecretLocation(
        "ssh_keys", "alias.ssh", KeyMatch.Exact("keys"),
        listOf(PathStep.Each, PathStep.Field("sealed")),
    )
    private val nested = SecretLocation(
        "remote", "alias.remote", KeyMatch.Exact("config"),
        listOf(PathStep.Field("certificate"), PathStep.Field("key")),
    )
    private val prefixed = SecretLocation("sync", "alias.sync", KeyMatch.Prefix("secret_"))
    private val every = SecretLocation("plugin", "alias.plugin", KeyMatch.Every)
    private val catalog = listOf(whole, array, nested, prefixed, every)

    private fun codec(
        stores: Map<String, FakeStore>,
        sealer: FakeSealer,
        locations: List<SecretLocation> = catalog,
    ) = FullBackupSecretsCodec(locations, { stores.getValue(it) }, { sealer })

    private fun sshJson(sealer: FakeSealer, first: String? = "key one", second: String? = "key two") =
        JSONArray().apply {
            put(JSONObject().put("id", "a").put("createdAt", 1_700_000_000_000L).put("passphrase", true).apply {
                first?.let { put("sealed", sealed(sealer, it)) }
            })
            put(JSONObject().put("id", "b").put("name", "second").apply {
                second?.let { put("sealed", sealed(sealer, it)) }
            })
        }.toString()

    private fun remoteJson(sealer: FakeSealer) = JSONObject()
        .put("port", 8443)
        .put("certificate", JSONObject().put("cert", "PEM").put("key", sealed(sealer, "tls private key")))
        .toString()

    private fun allStores(sealer: FakeSealer) = mapOf(
        "ai" to FakeStore(mapOf("api_key" to sealed(sealer, "sk-live"), "model" to "m1")),
        "ssh_keys" to FakeStore(mapOf("keys" to sshJson(sealer))),
        "remote" to FakeStore(mapOf("config" to remoteJson(sealer))),
        "sync" to FakeStore(mapOf("secret_webdav" to sealed(sealer, "dav pw"), "other" to "keep")),
        "plugin" to FakeStore(mapOf("p/token" to sealed(sealer, "plugin token"))),
    )

    @Test
    fun `every location type round-trips onto another device's key`() {
        val stores = allStores(oldDevice)
        val exported = codec(stores, oldDevice).export()
        assertEquals(6, exported.count)
        assertEquals(0, exported.unreadable)

        val result = codec(stores, newDevice).rebind(exported.json)
        assertEquals(6, result.rebound)
        assertEquals(0, result.missing + result.changed + result.unknown)

        assertEquals("sk-live", plainOf(newDevice, stores.getValue("ai").values.getValue("api_key")))
        val ssh = JSONArray(stores.getValue("ssh_keys").values.getValue("keys"))
        assertEquals("key one", plainOf(newDevice, ssh.getJSONObject(0).getString("sealed")))
        assertEquals("key two", plainOf(newDevice, ssh.getJSONObject(1).getString("sealed")))
        val remote = JSONObject(stores.getValue("remote").values.getValue("config"))
        assertEquals("tls private key", plainOf(newDevice, remote.getJSONObject("certificate").getString("key")))
        assertEquals("dav pw", plainOf(newDevice, stores.getValue("sync").values.getValue("secret_webdav")))
        assertEquals("plugin token", plainOf(newDevice, stores.getValue("plugin").values.getValue("p/token")))
        try {
            oldDevice.open(Base64.getDecoder().decode(stores.getValue("ai").values.getValue("api_key")))
            fail("the old device key must no longer open the value")
        } catch (expected: IllegalArgumentException) {
        }
    }

    @Test
    fun `a json location changes only its field and keeps every other field`() {
        val stores = allStores(oldDevice)
        val before = JSONArray(stores.getValue("ssh_keys").values.getValue("keys"))
        val remoteBefore = JSONObject(stores.getValue("remote").values.getValue("config"))
        val exported = codec(stores, oldDevice).export()
        codec(stores, newDevice).rebind(exported.json)

        val after = JSONArray(stores.getValue("ssh_keys").values.getValue("keys"))
        for (index in 0 until 2) {
            val a = after.getJSONObject(index)
            val b = before.getJSONObject(index)
            a.remove("sealed")
            b.remove("sealed")
            assertEquals(b.fields(), a.fields())
        }
        val remoteAfter = JSONObject(stores.getValue("remote").values.getValue("config"))
        assertEquals(8443, remoteAfter.getInt("port"))
        assertEquals("PEM", remoteAfter.getJSONObject("certificate").getString("cert"))
        remoteAfter.getJSONObject("certificate").remove("key")
        remoteBefore.getJSONObject("certificate").remove("key")
        assertEquals(remoteBefore.fields(), remoteAfter.fields())
        assertEquals("m1", stores.getValue("ai").values["model"])
        assertEquals("keep", stores.getValue("sync").values["other"])
    }

    @Test
    fun `an entry inside a json array is found at any position`() {
        val stores = mapOf("ssh_keys" to FakeStore(mapOf("keys" to sshJson(oldDevice, first = null))))
        val exported = codec(stores, oldDevice, listOf(array)).export()
        assertEquals(1, exported.count)
        val entry = JSONObject(String(exported.json)).getJSONArray("entries").getJSONObject(0)
        assertEquals("/1/sealed", entry.getString("path"))

        val result = codec(stores, newDevice, listOf(array)).rebind(exported.json)
        assertEquals(1, result.rebound)
        val keys = JSONArray(stores.getValue("ssh_keys").values.getValue("keys"))
        assertFalse(keys.getJSONObject(0).has("sealed"))
        assertEquals("key two", plainOf(newDevice, keys.getJSONObject(1).getString("sealed")))
    }

    @Test
    fun `a prefix location skips other keys and a every location takes all string values`() {
        val stores = mapOf(
            "sync" to FakeStore(mapOf("secret_a" to sealed(oldDevice, "A"), "setting" to "plain", "secret_b" to sealed(oldDevice, "B"))),
        )
        val exported = codec(stores, oldDevice, listOf(prefixed)).export()
        assertEquals(2, exported.count)
        assertEquals(0, exported.unreadable)
        val keys = JSONObject(String(exported.json)).getJSONArray("entries").let { list ->
            (0 until list.length()).map { list.getJSONObject(it).getString("key") }
        }
        assertEquals(listOf("secret_a", "secret_b"), keys)
    }

    @Test
    fun `a sealed value the old key cannot open is counted, left out and left alone`() {
        val lostKey = FakeSealer(0x77)
        val stores = mapOf(
            "sync" to FakeStore(
                mapOf(
                    "secret_ok" to sealed(oldDevice, "good"),
                    "secret_lost" to sealed(lostKey, "gone"),
                    "secret_text" to "not base64 !!",
                ),
            ),
            "ssh_keys" to FakeStore(mapOf("keys" to "{ not json")),
        )
        val locations = listOf(prefixed, array)
        val exported = codec(stores, oldDevice, locations).export()
        assertEquals(1, exported.count)
        assertEquals(3, exported.unreadable)
        assertFalse(String(exported.json).contains("gone"))
        val lostBefore = stores.getValue("sync").values.getValue("secret_lost")

        val result = codec(stores, newDevice, locations).rebind(exported.json)
        assertEquals(1, result.rebound)
        assertEquals(lostBefore, stores.getValue("sync").values["secret_lost"])
        assertEquals("not base64 !!", stores.getValue("sync").values["secret_text"])
        assertEquals("{ not json", stores.getValue("ssh_keys").values["keys"])
    }

    @Test
    fun `empty values and absent fields are not secrets`() {
        val stores = catalog.associate { it.prefs to FakeStore() } + mapOf(
            "ai" to FakeStore(mapOf("api_key" to "")),
            "ssh_keys" to FakeStore(mapOf("keys" to """[{"id":"a","sealed":""},{"id":"b"},{"id":"c","sealed":5},"text",null]""")),
            "remote" to FakeStore(mapOf("config" to """{"certificate":null}""")),
        )
        val exported = codec(stores, oldDevice).export()
        assertEquals(0, exported.count)
        assertEquals(0, exported.unreadable)
        val result = codec(stores, newDevice).rebind(exported.json)
        assertEquals(0, result.rebound)
        assertEquals(0, stores.getValue("ssh_keys").commits)
    }

    @Test
    fun `an empty store exports an empty document that rebinds to nothing`() {
        val stores = catalog.associate { it.prefs to FakeStore() }
        val exported = codec(stores, oldDevice).export()
        assertEquals(0, exported.count)
        assertEquals(0, codec(stores, newDevice).rebind(exported.json).rebound)
    }

    @Test
    fun `places that are gone are counted as missing`() {
        val stores = allStores(oldDevice)
        val exported = codec(stores, oldDevice).export()

        stores.getValue("ai").values.clear()
        stores.getValue("ssh_keys").values["keys"] = JSONArray().put(JSONObject().put("id", "a")).toString()
        stores.getValue("remote").values["config"] = """{"port":1}"""
        val result = codec(stores, newDevice).rebind(exported.json)
        assertEquals(2, result.rebound)
        assertEquals(4, result.missing)
        assertEquals(0, result.changed)
    }

    @Test
    fun `a value replaced since the export is not overwritten`() {
        val stores = allStores(oldDevice)
        val exported = codec(stores, oldDevice).export()
        val replaced = sealed(newDevice, "typed after the restore")
        stores.getValue("ai").values["api_key"] = replaced

        val result = codec(stores, newDevice).rebind(exported.json)
        assertEquals(1, result.changed)
        assertEquals(5, result.rebound)
        assertEquals(replaced, stores.getValue("ai").values["api_key"])
    }

    @Test
    fun `an unknown format or schema is refused before anything is written`() {
        val stores = allStores(oldDevice)
        val exported = codec(stores, oldDevice).export()
        val snapshot = stores.mapValues { it.value.values.toMap() }

        fun refuse(bytes: ByteArray) {
            try {
                codec(stores, newDevice).rebind(bytes)
                fail("expected a refusal")
            } catch (expected: SecretsDocumentException) {
            }
            assertEquals(snapshot, stores.mapValues { it.value.values.toMap() })
        }
        val doc = String(exported.json)
        refuse(doc.replace("\"schema\":1", "\"schema\":2").toByteArray())
        refuse(doc.replace("\"schema\":1", "\"schema\":0").toByteArray())
        refuse(doc.replace(FullBackupSecretsCodec.FORMAT, "other").toByteArray())
        refuse("not json".toByteArray())
        refuse("{}".toByteArray())
        refuse(JSONObject(doc).put("entries", "x").toString().toByteArray())
        refuse(JSONObject(doc).put("entries", JSONArray().put(1)).toString().toByteArray())
        refuse(JSONObject(doc).put("entries", JSONArray().put(JSONObject().put("prefs", "ai"))).toString().toByteArray())
    }

    @Test
    fun `a malformed entry refuses the whole document`() {
        val stores = mapOf("ai" to FakeStore(mapOf("api_key" to sealed(oldDevice, "k"))))
        val good = JSONObject(String(codec(stores, oldDevice, listOf(whole)).export().json))
        fun withEntry(change: JSONObject.() -> Unit): ByteArray {
            val copy = JSONObject(good.toString())
            copy.getJSONArray("entries").getJSONObject(0).change()
            return copy.toString().toByteArray()
        }
        for (bad in listOf(
            withEntry { put("plain", "***") },
            withEntry { put("path", "no-slash") },
            withEntry { remove("alias") },
            withEntry { put("prefs", "") },
        )) {
            try {
                codec(stores, newDevice, listOf(whole)).rebind(bad)
                fail("expected a refusal")
            } catch (expected: SecretsDocumentException) {
            }
        }
        assertEquals("k", plainOf(oldDevice, stores.getValue("ai").values.getValue("api_key")))
    }

    @Test
    fun `entries no location accepts are never written`() {
        val stores = mapOf(
            "ai" to FakeStore(mapOf("api_key" to sealed(oldDevice, "k"), "model" to "m")),
            "appearance" to FakeStore(mapOf("theme" to "dark")),
        )
        val base = JSONObject(String(codec(stores, oldDevice, listOf(whole)).export().json))
        val template = base.getJSONArray("entries").getJSONObject(0)
        fun copy(change: JSONObject.() -> Unit) = JSONObject(template.toString()).apply(change)
        base.put(
            "entries",
            JSONArray()
                .put(copy { put("prefs", "appearance"); put("key", "theme") })
                .put(copy { put("alias", "alias.other") })
                .put(copy { put("key", "model") })
                .put(copy { put("key", "other"); put("path", "/x") }),
        )
        val result = codec(stores, newDevice, listOf(whole)).rebind(base.toString().toByteArray())
        assertEquals(4, result.unknown)
        assertEquals(0, result.rebound)
        assertEquals("dark", stores.getValue("appearance").values["theme"])
        assertEquals("m", stores.getValue("ai").values["model"])
        assertEquals("k", plainOf(oldDevice, stores.getValue("ai").values.getValue("api_key")))
    }

    @Test
    fun `a value covered by two locations is exported and rebound once`() {
        val stores = mapOf("sync" to FakeStore(mapOf("secret_a" to sealed(oldDevice, "A"))))
        val locations = listOf(prefixed, SecretLocation("sync", "alias.sync", KeyMatch.Every))
        val exported = codec(stores, oldDevice, locations).export()
        assertEquals(1, exported.count)

        val doubled = JSONObject(String(exported.json))
        val entries = doubled.getJSONArray("entries")
        entries.put(entries.getJSONObject(0))
        val result = codec(stores, newDevice, locations).rebind(doubled.toString().toByteArray())
        assertEquals(1, result.rebound)
        assertEquals(0, result.changed)
        assertEquals(1, stores.getValue("sync").commits)
    }

    @Test
    fun `an entry mixing a whole value and a field of one key is refused`() {
        val stores = mapOf("ai" to FakeStore(mapOf("api_key" to sealed(oldDevice, "k"))))
        val doc = JSONObject(String(codec(stores, oldDevice, listOf(whole)).export().json))
        val entries = doc.getJSONArray("entries")
        entries.put(JSONObject(entries.getJSONObject(0).toString()).put("path", "/a"))
        try {
            codec(stores, newDevice, listOf(whole)).rebind(doc.toString().toByteArray())
            fail("expected a refusal")
        } catch (expected: SecretsDocumentException) {
        }
    }

    @Test
    fun `plaintext bytes are zeroed after export and after rebind`() {
        val stores = allStores(oldDevice)
        val exported = codec(stores, oldDevice).export()
        assertTrue(oldDevice.opened.isNotEmpty())
        assertTrue(oldDevice.opened.all { bytes -> bytes.all { it == 0.toByte() } })

        codec(stores, newDevice).rebind(exported.json)
        assertEquals(6, newDevice.sealedInputs.size)
        assertTrue(newDevice.sealedInputs.all { bytes -> bytes.isNotEmpty() && bytes.all { it == 0.toByte() } })
    }

    @Test
    fun `a failed write is reported and a failed seal leaves the value`() {
        val stores = mapOf("ai" to FakeStore(mapOf("api_key" to sealed(oldDevice, "k"))))
        val exported = codec(stores, oldDevice, listOf(whole)).export()
        val before = stores.getValue("ai").values.getValue("api_key")

        stores.getValue("ai").failCommit = true
        try {
            codec(stores, newDevice, listOf(whole)).rebind(exported.json)
            fail("expected a write failure")
        } catch (expected: IOException) {
        }
        stores.getValue("ai").failCommit = false
        newDevice.failSeal = true
        try {
            codec(stores, newDevice, listOf(whole)).rebind(exported.json)
            fail("expected a seal failure")
        } catch (expected: IllegalStateException) {
        }
        newDevice.failSeal = false
        assertEquals(before, stores.getValue("ai").values["api_key"])
    }

    @Test
    fun `the exported document carries no sealed bytes and the plaintext only as base64`() {
        val stores = mapOf("ai" to FakeStore(mapOf("api_key" to sealed(oldDevice, "sk-secret"))))
        val exported = codec(stores, oldDevice, listOf(whole)).export()
        val entry = JSONObject(String(exported.json)).getJSONArray("entries").getJSONObject(0)
        assertEquals("sk-secret", String(Base64.getDecoder().decode(entry.getString("plain"))))
        assertFalse(String(exported.json).contains(stores.getValue("ai").values.getValue("api_key")))
        assertEquals(64, entry.getString("sealedSha256").length)
        assertNull(entry.optString("sealed", null))
    }

    @Test
    fun `pointers escape slashes and tildes in field names`() {
        val pointer = SecretPointer.of("a/b", "c~d", "3")
        assertEquals("/a~1b/c~0d/3", pointer)
        assertEquals(listOf("a/b", "c~d", "3"), SecretPointer.tokens(pointer))
        assertEquals(emptyList<String>(), SecretPointer.tokens(""))
        assertNull(SecretPointer.tokens("x"))
        val location = SecretLocation("p", "a", KeyMatch.Every, listOf(PathStep.Field("a/b"), PathStep.Field("c~d"), PathStep.Each))
        assertTrue(location.accepts(pointer))
        assertFalse(location.accepts("/a~1b/c~0d/-1"))
        assertFalse(location.accepts("/a~1b/c~0d/x"))
        assertFalse(location.accepts("/a~1b/c~0d"))
    }

    @Test
    fun `a legacy blob with line breaks still opens`() {
        val wrapped = sealed(oldDevice, "wrapped value").chunked(4).joinToString("\n")
        val stores = mapOf("ai" to FakeStore(mapOf("api_key" to wrapped)))
        val exported = codec(stores, oldDevice, listOf(whole)).export()
        assertEquals(1, exported.count)
        assertEquals(1, codec(stores, newDevice, listOf(whole)).rebind(exported.json).rebound)
        assertArrayEquals(
            "wrapped value".toByteArray(),
            newDevice.open(Base64.getDecoder().decode(stores.getValue("ai").values.getValue("api_key"))),
        )
    }
}
