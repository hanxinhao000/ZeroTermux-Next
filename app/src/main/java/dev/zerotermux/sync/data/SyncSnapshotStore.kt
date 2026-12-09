package dev.zerotermux.sync.data

import dev.zerotermux.common.writeFileAtomic
import dev.zerotermux.sync.SyncAppConfig
import dev.zerotermux.sync.SyncSection
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pre-overwrite backups: before a sync run replaces either side's content, the outgoing copy
 * lands here so a mistaken merge can be undone from the settings page. Each snapshot holds the
 * configuration as its `config.json` section object plus — when keys were part of the
 * overwrite — the already-sealed `keys.ztenc` envelope verbatim; key material is never stored
 * unsealed. Only the newest [RETAINED] snapshots are kept.
 */
internal class SyncSnapshotStore(private val dir: File) {

    enum class Origin { Local, Remote }

    /** What the settings list shows: when, which side lost content, and which sections. */
    data class Snapshot(
        val id: String,
        val at: Long,
        val origin: Origin,
        val sections: List<SyncSection>,
    )

    /** A snapshot's full content: [config] is null when the snapshot only carried keys. */
    data class Entry(val snapshot: Snapshot, val config: SyncAppConfig?, val keysEnvelope: ByteArray?)

    /** Newest first; directories that fail to parse are skipped, not fatal. */
    fun list(): List<Snapshot> =
        dir.listFiles { file -> file.isDirectory }
            ?.mapNotNull { readMeta(it) }
            ?.sortedByDescending { it.at }
            ?: emptyList()

    fun read(id: String): Entry? {
        val folder = snapshotDir(id) ?: return null
        val meta = readMeta(folder) ?: return null
        val configFile = File(folder, CONFIG_NAME)
        val config = if (configFile.isFile) {
            runCatching {
                SyncFileCodec.configFromSectionJson(JSONObject(configFile.readText(Charsets.UTF_8)))
            }.getOrNull()
        } else {
            null
        }
        val keysFile = File(folder, SyncFileCodec.KEYS_NAME)
        val keys = if (keysFile.isFile) keysFile.readBytes() else null
        return Entry(meta, config, keys)
    }

    fun write(
        origin: Origin,
        at: Long,
        sections: Set<SyncSection>,
        config: SyncAppConfig?,
        keysEnvelope: ByteArray?,
    ) {
        val id = "${at}-${origin.name.lowercase()}-${System.nanoTime().toString(16)}"
        val folder = File(dir, id)
        folder.mkdirs()
        val meta = JSONObject()
            .put("format", FORMAT)
            .put("schema", SCHEMA)
            .put("at", at)
            .put("origin", origin.name)
            .put("sections", JSONArray().also { array ->
                sections.sortedBy { it.ordinal }.forEach { array.put(it.name) }
            })
        writeFileAtomic(File(folder, META_NAME), meta.toString().toByteArray(Charsets.UTF_8))
        if (config != null) {
            writeFileAtomic(
                File(folder, CONFIG_NAME),
                SyncFileCodec.configSectionJson(config).toString().toByteArray(Charsets.UTF_8),
            )
        }
        if (keysEnvelope != null) {
            writeFileAtomic(File(folder, SyncFileCodec.KEYS_NAME), keysEnvelope)
        }
        prune()
    }

    private fun prune() {
        val folders = dir.listFiles { file -> file.isDirectory }
            ?.sortedByDescending { it.name } ?: return
        folders.drop(RETAINED).forEach { it.deleteRecursively() }
    }

    private fun readMeta(folder: File): Snapshot? {
        val text = runCatching { File(folder, META_NAME).readText(Charsets.UTF_8) }.getOrNull()
            ?: return null
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
        if (root.optString("format") != FORMAT || root.optInt("schema") != SCHEMA) return null
        val origin = Origin.entries.firstOrNull { it.name == root.optString("origin") }
            ?: return null
        val sections = root.optJSONArray("sections")?.let { array ->
            (0 until array.length()).mapNotNull { index ->
                SyncSection.entries.firstOrNull { it.name == array.optString(index) }
            }
        }.orEmpty()
        return Snapshot(
            id = folder.name,
            at = root.optLong("at"),
            origin = origin,
            sections = sections,
        )
    }

    private fun snapshotDir(id: String): File? {
        if (id.any { it == '/' || it == '\\' || it == '.' }) return null
        return File(dir, id).takeIf { it.isDirectory }
    }

    private companion object {
        const val RETAINED = 5
        const val FORMAT = "zerotermux-sync-snapshot"
        const val SCHEMA = 1
        const val META_NAME = "meta.json"
        const val CONFIG_NAME = "config.json"
    }
}
