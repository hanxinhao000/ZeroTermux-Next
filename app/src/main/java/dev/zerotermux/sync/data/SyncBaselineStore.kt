package dev.zerotermux.sync.data

import dev.zerotermux.common.writeFileAtomic
import dev.zerotermux.sync.SyncAppConfig
import java.io.File
import org.json.JSONObject

/**
 * The content both sides held after the last completed exchange — the three-way merge's common
 * ancestor. The configuration is kept as its `config.json` section object; keys are kept only
 * as each key's id and content fingerprint, never as key material. The file lives in the app's
 * private directory and is rewritten atomically, so a crash mid-write cannot leave a torn
 * baseline.
 */
internal class SyncBaselineStore(private val file: File) {

    /** [config] is null only in memory; a stored baseline always carries one. */
    data class Baseline(
        val config: SyncAppConfig,
        val keyFingerprints: Map<String, String>,
        val savedAt: Long,
    )

    fun read(): Baseline? {
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return null
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
        if (root.optString("format") != FORMAT || root.optInt("schema") != SCHEMA) return null
        val config = root.optJSONObject("config")?.let(SyncFileCodec::configFromSectionJson)
            ?: return null
        val keys = root.optJSONObject("keys") ?: JSONObject()
        val fingerprints = keys.keys().asSequence().associateWith { keys.optString(it) }
        return Baseline(config, fingerprints, root.optLong("savedAt"))
    }

    fun write(baseline: Baseline, at: Long) {
        val root = JSONObject()
            .put("format", FORMAT)
            .put("schema", SCHEMA)
            .put("savedAt", at)
            .put("config", SyncFileCodec.configSectionJson(baseline.config))
            .put("keys", JSONObject().also { keys ->
                baseline.keyFingerprints.forEach { (id, fp) -> keys.put(id, fp) }
            })
        writeFileAtomic(file, root.toString().toByteArray(Charsets.UTF_8))
    }

    private companion object {
        const val FORMAT = "zerotermux-sync-baseline"
        const val SCHEMA = 1
    }
}
