package dev.zerotermux.sync.data

import dev.zerotermux.common.ThemeColor
import dev.zerotermux.common.ThemeMode
import dev.zerotermux.settings.AppLanguage
import dev.zerotermux.settings.AppearanceSettings
import dev.zerotermux.settings.Destination
import dev.zerotermux.settings.HomeDisplaySettings
import dev.zerotermux.settings.NavigationSettings
import dev.zerotermux.ssh.SshKey
import dev.zerotermux.ssh.SshKeyOrigin
import dev.zerotermux.ssh.SshKeyType
import dev.zerotermux.sync.SyncAppConfig
import dev.zerotermux.sync.SyncFailure
import dev.zerotermux.sync.SyncKeyMaterial
import dev.zerotermux.sync.SyncPluginEntry
import dev.zerotermux.sync.SyncSection
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The sync file format: what a `config.json` round-trips, which sections count as changed, and
 * how the encrypted `keys.ztenc` payload list survives encode/decode.
 */
class SyncFileCodecTest {

    @Test
    fun `a full config round-trips through encode and decode`() {
        val config = sampleConfig()
        val decoded = SyncFileCodec.decodeConfig(SyncFileCodec.encodeConfig(config, MODIFIED_AT))

        // JSONObject does not preserve key order, so the raw host/profile arrays compare by
        // fingerprint; the structured sections compare directly.
        assertEquals(
            SyncFileCodec.configFingerprint(config),
            SyncFileCodec.configFingerprint(decoded.config),
        )
        assertEquals(config.plugins, decoded.config.plugins)
        assertEquals(config.appearance, decoded.config.appearance)
        assertEquals(config.navigation, decoded.config.navigation)
        assertEquals(config.language, decoded.config.language)
        assertEquals(MODIFIED_AT, decoded.modifiedAt)
    }

    @Test
    fun `an empty config decodes to all-null sections`() {
        val decoded = SyncFileCodec.decodeConfig(SyncFileCodec.encodeConfig(SyncAppConfig(), 1L))
        assertEquals(SyncAppConfig(), decoded.config)
    }

    @Test
    fun `a foreign format or schema is refused`() {
        val wrongFormat = JSONObject()
            .put("format", "something-else")
            .put("schema", SyncFileCodec.SCHEMA)
            .put("config", JSONObject())
            .toString().toByteArray()
        assertFormatFailure { SyncFileCodec.decodeConfig(wrongFormat) }

        val wrongSchema = JSONObject()
            .put("format", SyncFileCodec.FORMAT)
            .put("schema", SyncFileCodec.SCHEMA + 1)
            .put("config", JSONObject())
            .toString().toByteArray()
        assertFormatFailure { SyncFileCodec.decodeConfig(wrongSchema) }
    }

    @Test
    fun `bytes that are not JSON are a format failure`() {
        assertFormatFailure { SyncFileCodec.decodeConfig("not json".toByteArray()) }
    }

    @Test
    fun `the same content fingerprints equal regardless of construction`() {
        assertEquals(
            SyncFileCodec.configFingerprint(sampleConfig()),
            SyncFileCodec.configFingerprint(sampleConfig()),
        )
        val changed = sampleConfig().copy(
            plugins = listOf(SyncPluginEntry("other", "1.0", true)),
        )
        assertTrue(
            SyncFileCodec.configFingerprint(sampleConfig()) !=
                SyncFileCodec.configFingerprint(changed),
        )
    }

    @Test
    fun `differing sections names exactly what changed`() {
        val local = sampleConfig()
        assertEquals(
            emptySet<SyncSection>(),
            SyncFileCodec.differingSections(local, local),
        )
        assertEquals(
            setOf(SyncSection.Plugins),
            SyncFileCodec.differingSections(
                local,
                local.copy(plugins = listOf(SyncPluginEntry("x", "1", false))),
            ),
        )
        // Appearance, navigation and language all count as the Settings section.
        assertEquals(
            setOf(SyncSection.Settings),
            SyncFileCodec.differingSections(
                local,
                local.copy(language = AppLanguage.English),
            ),
        )
        assertEquals(
            setOf(SyncSection.Hosts, SyncSection.Settings),
            SyncFileCodec.differingSections(
                local,
                local.copy(
                    sshHostsJson = """[{"id":"h2"}]""",
                    appearance = AppearanceSettings(ThemeMode.Dark, ThemeColor.Green),
                ),
            ),
        )
    }

    @Test
    fun `key materials round-trip through the keys payload`() {
        val keys = listOf(
            sampleKeyMaterial("k1"),
            sampleKeyMaterial("k2", SshKeyType.EcdsaP384),
            sampleKeyMaterial("k3", SshKeyType.Rsa),
        )
        val decoded = SyncFileCodec.decodeKeys(SyncFileCodec.encodeKeys(keys))
        assertEquals(keys.map { it.key }, decoded.map { it.key })
        assertTrue(decoded[0].material.contentEquals(keys[0].material))
        assertTrue(decoded[1].material.contentEquals(keys[1].material))
        assertTrue(decoded[2].material.contentEquals(keys[2].material))
    }

    @Test
    fun `key fingerprint does not depend on list order`() {
        val a = sampleKeyMaterial("a")
        val b = sampleKeyMaterial("b")
        assertEquals(
            SyncFileCodec.keysFingerprint(listOf(a, b)),
            SyncFileCodec.keysFingerprint(listOf(b, a)),
        )
    }

    @Test
    fun `unreadable key entries are skipped, security keys never decode`() {
        val array = JSONArray()
        array.put(JSONObject().put("id", "")) // blank id
        array.put(JSONObject().put("id", "sec").put("type", "Ed25519Sk").put("material", "AAAA"))
        array.put(JSONObject().put("id", "bad").put("type", "Ed25519").put("material", "!!!not-base64!!!"))
        array.put(JSONObject().put("id", "ok").put("type", "Ed25519").put("material", "a2V5"))
        val decoded = SyncFileCodec.decodeKeys(JSONObject().put("keys", array).toString().toByteArray())
        assertEquals(listOf("ok"), decoded.map { it.key.id })
    }

    @Test
    fun `absent sections stay absent rather than decoding to defaults`() {
        val decoded = SyncFileCodec.decodeConfig(
            SyncFileCodec.encodeConfig(SyncAppConfig(language = AppLanguage.Korean), 5L),
        )
        assertNull(decoded.config.sshHostsJson)
        assertNull(decoded.config.plugins)
        assertNull(decoded.config.appearance)
        assertEquals(AppLanguage.Korean, decoded.config.language)
    }

    private fun assertFormatFailure(block: () -> Unit) {
        try {
            block()
            fail("expected a SyncException with SyncFailure.Format")
        } catch (e: SyncException) {
            assertEquals(SyncFailure.Format, e.failure)
        }
    }

    private fun sampleConfig() = SyncAppConfig(
        sshHostsJson = """[{"id":"h1","name":"box","address":"192.0.2.1","port":22}]""",
        runtimeProfilesJson = """[{"id":"p1","name":"dev"}]""",
        plugins = listOf(SyncPluginEntry("termux-api", "1.2.3", true)),
        appearance = AppearanceSettings(ThemeMode.System, ThemeColor.Blue),
        navigation = NavigationSettings(
            Destination.Environments,
            HomeDisplaySettings(showLocal = true, showSsh = true, sshFirst = false),
        ),
        language = AppLanguage.Chinese,
    )

    private fun sampleKeyMaterial(id: String, type: SshKeyType = SshKeyType.Ed25519) = SyncKeyMaterial(
        key = SshKey(
            id = id,
            name = "key-$id",
            type = type,
            origin = SshKeyOrigin.Imported,
            passphrase = false,
            pin = false,
            createdAt = 1234L,
            blob = "AAAAC3NzaC1lZDI1NTE5AAAAIFakeBlobForCodecTestOnly0000",
        ),
        material = byteArrayOf(1, 2, 3, id[0].code.toByte()),
    )

    private companion object {
        const val MODIFIED_AT = 1_700_000_000_000L
    }
}
