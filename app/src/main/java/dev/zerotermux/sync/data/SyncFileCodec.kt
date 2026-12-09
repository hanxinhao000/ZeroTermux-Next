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
import java.security.MessageDigest
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject

/**
 * The on-the-wire format, versioned so a future build can read older files and refuse ones it
 * does not know. `config.json` is plain JSON — nothing in it is secret — carrying the app
 * configuration sections; `keys.ztenc` is the [SyncCipher] envelope around a small JSON list of
 * SSH private keys, so key material only ever travels encrypted under the user's sync passphrase.
 *
 * Unknown sections are ignored on read and dropped on write, which keeps the format extensible;
 * an unknown `format` or `schema` fails with [SyncFailure.Format] instead of being misread.
 */
internal object SyncFileCodec {
    const val FORMAT = "zerotermux-sync"
    const val SCHEMA = 1
    const val CONFIG_NAME = "config.json"
    const val KEYS_NAME = "keys.ztenc"

    /** A decoded `config.json`: the sections plus the `modifiedAt` the file claims. */
    data class RemoteConfig(val config: SyncAppConfig, val modifiedAt: Long)

    fun encodeConfig(config: SyncAppConfig, modifiedAt: Long): ByteArray =
        JSONObject()
            .put("format", FORMAT)
            .put("schema", SCHEMA)
            .put("modifiedAt", modifiedAt)
            .put("config", configJson(config))
            .toString()
            .toByteArray(Charsets.UTF_8)

    fun decodeConfig(bytes: ByteArray): RemoteConfig {
        val root = parse(bytes)
        if (root.optString("format") != FORMAT || root.optInt("schema") != SCHEMA) {
            throw SyncException(SyncFailure.Format, "unsupported sync file format")
        }
        return RemoteConfig(
            config = configFromJson(root.optJSONObject("config") ?: JSONObject()),
            modifiedAt = root.optLong("modifiedAt"),
        )
    }

    /** The plaintext inside a `keys.ztenc` envelope: just the key list. */
    fun encodeKeys(keys: List<SyncKeyMaterial>): ByteArray =
        JSONObject().put("keys", keysJson(keys)).toString().toByteArray(Charsets.UTF_8)

    /** Decodes the plaintext; entries that cannot be read are skipped, not fatal. */
    fun decodeKeys(plain: ByteArray): List<SyncKeyMaterial> {
        val root = parse(plain)
        val array = root.optJSONArray("keys") ?: return emptyList()
        return (0 until array.length()).mapNotNull { index -> entry(array.optJSONObject(index)) }
    }

    /** The `config` object inside `config.json`; the baseline file stores the same shape. */
    fun configSectionJson(config: SyncAppConfig): JSONObject = configJson(config)

    fun configFromSectionJson(obj: JSONObject): SyncAppConfig = configFromJson(obj)

    /**
     * Content fingerprints for change detection: two devices holding the same logical
     * configuration produce the same hash regardless of JSON key order or formatting.
     */
    fun configFingerprint(config: SyncAppConfig): String = sha256(canonical(configJson(config)))

    /** One key's fingerprint: the merge compares keys by it without keeping key material. */
    fun keyFingerprint(material: SyncKeyMaterial): String = sha256(canonical(keyJson(material)))

    fun keysFingerprint(keys: List<SyncKeyMaterial>): String {
        val array = JSONArray()
        keys.sortedBy { it.key.id }.forEach { array.put(keyJson(it)) }
        return sha256(canonical(array))
    }

    /** The sections that differ between [local] and [remote]; Keys is the caller's business. */
    fun differingSections(local: SyncAppConfig, remote: SyncAppConfig): Set<SyncSection> {
        val l = configJson(local)
        val r = configJson(remote)
        val sections = mutableSetOf<SyncSection>()
        fun diff(key: String, section: SyncSection) {
            if (canonical(l.opt(key)) != canonical(r.opt(key))) sections += section
        }
        diff("sshHosts", SyncSection.Hosts)
        diff("runtimeProfiles", SyncSection.Profiles)
        diff("plugins", SyncSection.Plugins)
        if (canonical(l.opt("appearance")) != canonical(r.opt("appearance")) ||
            canonical(l.opt("navigation")) != canonical(r.opt("navigation")) ||
            canonical(l.opt("language")) != canonical(r.opt("language"))
        ) {
            sections += SyncSection.Settings
        }
        return sections
    }

    private fun parse(bytes: ByteArray): JSONObject =
        runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }
            .getOrElse { throw SyncException(SyncFailure.Format, "the sync file is not readable JSON") }

    private fun configJson(config: SyncAppConfig): JSONObject {
        val obj = JSONObject()
        config.sshHostsJson?.let { raw ->
            runCatching { JSONArray(raw) }.getOrNull()?.let { obj.put("sshHosts", it) }
        }
        config.runtimeProfilesJson?.let { raw ->
            runCatching { JSONArray(raw) }.getOrNull()?.let { obj.put("runtimeProfiles", it) }
        }
        config.plugins?.let { list ->
            obj.put("plugins", JSONArray().also { array ->
                list.forEach { entry ->
                    array.put(
                        JSONObject()
                            .put("id", entry.id)
                            .put("version", entry.version)
                            .put("enabled", entry.enabled),
                    )
                }
            })
        }
        config.appearance?.let { appearance ->
            obj.put(
                "appearance",
                JSONObject()
                    .put("mode", appearance.mode.name)
                    .put("color", appearance.color.name),
            )
        }
        config.navigation?.let { navigation ->
            obj.put(
                "navigation",
                JSONObject()
                    .put("startPage", navigation.startPage.name)
                    .put(
                        "home",
                        JSONObject()
                            .put("showLocal", navigation.home.showLocal)
                            .put("showSsh", navigation.home.showSsh)
                            .put("sshFirst", navigation.home.sshFirst),
                    ),
            )
        }
        config.language?.let { obj.put("language", it.name) }
        return obj
    }

    private fun configFromJson(obj: JSONObject): SyncAppConfig = SyncAppConfig(
        sshHostsJson = obj.optJSONArray("sshHosts")?.toString(),
        runtimeProfilesJson = obj.optJSONArray("runtimeProfiles")?.toString(),
        plugins = obj.optJSONArray("plugins")?.let { array ->
            (0 until array.length()).mapNotNull { index ->
                val entry = array.optJSONObject(index) ?: return@mapNotNull null
                SyncPluginEntry(
                    id = entry.optString("id"),
                    version = entry.optString("version"),
                    enabled = entry.optBoolean("enabled"),
                )
            }
        },
        appearance = obj.optJSONObject("appearance")?.let { value ->
            val mode = ThemeMode.entries.firstOrNull { it.name == value.optString("mode") }
            val color = ThemeColor.entries.firstOrNull { it.name == value.optString("color") }
            if (mode != null && color != null) AppearanceSettings(mode, color) else null
        },
        navigation = obj.optJSONObject("navigation")?.let { value ->
            val startPage = Destination.entries.firstOrNull { it.name == value.optString("startPage") }
            val home = value.optJSONObject("home")?.let { h ->
                HomeDisplaySettings(
                    showLocal = h.optBoolean("showLocal"),
                    showSsh = h.optBoolean("showSsh"),
                    sshFirst = h.optBoolean("sshFirst"),
                )
            }
            if (startPage != null && home != null) NavigationSettings(startPage, home) else null
        },
        language = AppLanguage.entries.firstOrNull { it.name == obj.optString("language") },
    )

    private fun keysJson(keys: List<SyncKeyMaterial>): JSONArray {
        val array = JSONArray()
        keys.forEach { material -> array.put(keyJson(material)) }
        return array
    }

    private fun keyJson(material: SyncKeyMaterial): JSONObject {
        val key = material.key
        return JSONObject()
            .put("id", key.id)
            .put("name", key.name)
            .put("type", key.type.name)
            .put("origin", key.origin.name)
            .put("passphrase", key.passphrase)
            .put("pin", key.pin)
            .put("createdAt", key.createdAt)
            .put("blob", key.blob)
            .put("material", Base64.getEncoder().encodeToString(material.material))
    }

    private fun entry(obj: JSONObject?): SyncKeyMaterial? {
        obj ?: return null
        val id = obj.optString("id")
        if (id.isBlank()) return null
        val type = SshKeyType.entries.firstOrNull { it.name == obj.optString("type") }
            ?.takeIf { !it.securityKey } ?: return null
        val material = runCatching {
            Base64.getDecoder().decode(obj.optString("material"))
        }.getOrNull() ?: return null
        val key = SshKey(
            id = id,
            name = obj.optString("name"),
            type = type,
            origin = SshKeyOrigin.entries.firstOrNull { it.name == obj.optString("origin") }
                ?: SshKeyOrigin.Imported,
            passphrase = obj.optBoolean("passphrase"),
            pin = obj.optBoolean("pin"),
            createdAt = obj.optLong("createdAt"),
            blob = obj.optString("blob"),
        )
        return SyncKeyMaterial(key, material)
    }

    /** JSON with object keys sorted recursively, so equal content hashes equal. */
    fun canonical(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> value.keys().asSequence().sorted().joinToString(",", "{", "}") { key ->
            "${quote(key)}:${canonical(value.opt(key))}"
        }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") {
            canonical(value.opt(it))
        }
        is String -> quote(value)
        is Number, is Boolean -> value.toString()
        else -> quote(value.toString())
    }

    private fun quote(text: String): String {
        val out = StringBuilder("\"")
        for (c in text) {
            when (c) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> if (c < ' ') out.append("\\u%04x".format(c.code)) else out.append(c)
            }
        }
        return out.append('"').toString()
    }

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
