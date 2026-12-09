package dev.zerotermux.sync.data

import dev.zerotermux.R
import dev.zerotermux.settings.AppLanguage
import dev.zerotermux.settings.AppearanceSettings
import dev.zerotermux.settings.NavigationSettings
import dev.zerotermux.sync.SyncAppConfig
import dev.zerotermux.sync.SyncConflict
import dev.zerotermux.sync.SyncConflictChoice
import dev.zerotermux.sync.SyncKeyMaterial
import dev.zerotermux.sync.SyncPluginEntry
import dev.zerotermux.sync.SyncSection
import org.json.JSONArray
import org.json.JSONObject

/**
 * The three-way merge behind every sync run: [base] is what both sides held after the last
 * exchange (empty on the first sync), [local] and [remote] the current contents. Per item —
 * one SSH host, profile, plugin, key, or a whole settings section — the side that changed
 * wins; a side that did not change never loses its counterpart's edit, and an item both
 * sides changed differently becomes a [SyncConflict] the person resolves before anything is
 * written. Nothing here touches storage or the network; the engine feeds it plain values.
 */
internal object SyncMerge {

    /**
     * One keyed section's merge. [order] lists the surviving item ids (local order first, then
     * remote-only additions); [values] holds the cleanly decided winners; [conflicts] the ids
     * both sides changed differently, each with its two candidates — a null candidate means
     * that side deleted or never had the item.
     */
    class SectionMerge<T> internal constructor(
        val order: List<String>,
        val values: Map<String, T>,
        val conflicts: Map<String, Conflict<T>>,
    ) {
        class Conflict<T>(val key: String, val local: T?, val remote: T?)

        /** Final id -> value once [sideFor] picks a side for every conflict key. */
        fun resolve(sideFor: (String) -> SyncConflictChoice): Map<String, T> {
            val out = LinkedHashMap<String, T>()
            for (id in order) {
                val conflict = conflicts[id]
                if (conflict == null) {
                    values[id]?.let { out[id] = it }
                } else {
                    val pick = if (sideFor(conflict.key) == SyncConflictChoice.Local) {
                        conflict.local
                    } else {
                        conflict.remote
                    }
                    if (pick != null) out[id] = pick
                }
            }
            return out
        }
    }

    /** The configuration half of a merge: six sections plus the conflicts found anywhere. */
    class ConfigMerge internal constructor(
        val conflicts: List<SyncConflict>,
        private val hosts: SectionMerge<JSONObject>,
        private val profiles: SectionMerge<JSONObject>,
        private val plugins: SectionMerge<SyncPluginEntry>,
        private val appearance: SectionMerge<AppearanceSettings>,
        private val navigation: SectionMerge<NavigationSettings>,
        private val language: SectionMerge<AppLanguage>,
        private val hostsPresent: Boolean,
        private val profilesPresent: Boolean,
        private val pluginsPresent: Boolean,
    ) {
        /** The merged configuration once every conflict has a side; absent sections stay absent. */
        fun config(sideFor: (String) -> SyncConflictChoice): SyncAppConfig {
            val hostItems = hosts.resolve(sideFor)
            val profileItems = profiles.resolve(sideFor)
            val pluginItems = plugins.resolve(sideFor)
            return SyncAppConfig(
                sshHostsJson = itemsJson(hostItems, hostsPresent),
                runtimeProfilesJson = itemsJson(profileItems, profilesPresent),
                plugins = if (pluginItems.isEmpty() && !pluginsPresent) {
                    null
                } else {
                    pluginItems.map { it.value }
                },
                appearance = appearance.resolve(sideFor)["appearance"],
                navigation = navigation.resolve(sideFor)["navigation"],
                language = language.resolve(sideFor)["language"],
            )
        }
    }

    /**
     * The keys half of a merge, compared by content fingerprint so the baseline's id ->
     * fingerprint pairs suffice — key material itself never enters the merge or the baseline.
     */
    class KeysMerge internal constructor(
        val conflicts: List<SyncConflict>,
        private val merge: SectionMerge<String>,
        private val localMaterials: Map<String, SyncKeyMaterial>,
        private val remoteMaterials: Map<String, SyncKeyMaterial>,
        private val localFps: Map<String, String>,
        private val remoteFps: Map<String, String>,
    ) {
        /** The merged key list once every conflict has a side, in merge order. */
        fun keys(sideFor: (String) -> SyncConflictChoice): List<SyncKeyMaterial> =
            merge.resolve(sideFor).map { (id, fp) -> materialFor(id, fp) }

        /** The merged id -> fingerprint pairs; the baseline stores exactly this shape. */
        fun fingerprints(sideFor: (String) -> SyncConflictChoice): Map<String, String> =
            merge.resolve(sideFor)

        private fun materialFor(id: String, fp: String): SyncKeyMaterial {
            val local = localMaterials[id]
            if (local != null && localFps[id] == fp) return local
            val remote = remoteMaterials[id]
            if (remote != null && remoteFps[id] == fp) return remote
            // The winning fingerprint always comes from one of the two sides; reaching here
            // means the bookkeeping above disagrees, which no input can produce.
            return local ?: remote ?: error("merged key $id has no material")
        }
    }

    fun mergeConfig(base: SyncAppConfig?, local: SyncAppConfig, remote: SyncAppConfig): ConfigMerge {
        val b = base ?: SyncAppConfig()
        val hosts = items(
            hostItems(b.sshHostsJson), hostItems(local.sshHostsJson), hostItems(remote.sshHostsJson),
            same = ::sameJson,
            keyOf = { "hosts:$it" },
        )
        val profiles = items(
            profileItems(b.runtimeProfilesJson), profileItems(local.runtimeProfilesJson),
            profileItems(remote.runtimeProfilesJson),
            same = ::sameJson,
            keyOf = { "profiles:$it" },
        )
        val plugins = items(
            pluginItems(b.plugins), pluginItems(local.plugins), pluginItems(remote.plugins),
            same = { a, c -> a == c },
            keyOf = { "plugins:$it" },
        )
        val appearance = items(
            scalarItems(b.appearance, "appearance"), scalarItems(local.appearance, "appearance"),
            scalarItems(remote.appearance, "appearance"),
            same = { a, c -> a == c },
            keyOf = { "settings:$it" },
        )
        val navigation = items(
            scalarItems(b.navigation, "navigation"), scalarItems(local.navigation, "navigation"),
            scalarItems(remote.navigation, "navigation"),
            same = { a, c -> a == c },
            keyOf = { "settings:$it" },
        )
        val language = items(
            scalarItems(b.language, "language"), scalarItems(local.language, "language"),
            scalarItems(remote.language, "language"),
            same = { a, c -> a == c },
            keyOf = { "settings:$it" },
        )
        val conflicts = ArrayList<SyncConflict>()
        hosts.conflicts.values.forEach { c ->
            conflicts += conflict(
                c, SyncSection.Hosts, R.string.sync_section_hosts, c.local ?: c.remote,
                name = { json -> hostName(json) },
            )
        }
        profiles.conflicts.values.forEach { c ->
            conflicts += conflict(
                c, SyncSection.Profiles, R.string.sync_section_profiles, c.local ?: c.remote,
                name = { json -> profileName(json) },
            )
        }
        plugins.conflicts.values.forEach { c ->
            conflicts += conflict(
                c, SyncSection.Plugins, R.string.sync_section_plugins, c.local ?: c.remote,
                name = { it.id },
            )
        }
        listOf(
            Triple(appearance, SyncSection.Settings, R.string.sync_item_appearance),
            Triple(navigation, SyncSection.Settings, R.string.sync_item_navigation),
            Triple(language, SyncSection.Settings, R.string.sync_item_language),
        ).forEach { (merge, section, label) ->
            merge.conflicts.values.forEach { c ->
                conflicts += SyncConflict(
                    key = c.key,
                    section = section,
                    kindLabel = label,
                    name = null,
                    localDeleted = c.local == null,
                    remoteDeleted = c.remote == null,
                )
            }
        }
        return ConfigMerge(
            conflicts = conflicts,
            hosts = hosts,
            profiles = profiles,
            plugins = plugins,
            appearance = appearance,
            navigation = navigation,
            language = language,
            hostsPresent = b.sshHostsJson != null || local.sshHostsJson != null || remote.sshHostsJson != null,
            profilesPresent = b.runtimeProfilesJson != null ||
                local.runtimeProfilesJson != null || remote.runtimeProfilesJson != null,
            pluginsPresent = b.plugins != null || local.plugins != null || remote.plugins != null,
        )
    }

    /**
     * Merges the key sets. [base] holds id -> fingerprint pairs from the baseline; a null
     * [remote] means the remote keys file is absent and the baseline's set stands in for it,
     * so a missing file never reads as "remote deleted every key".
     */
    fun mergeKeys(
        base: Map<String, String>?,
        local: List<SyncKeyMaterial>,
        remote: List<SyncKeyMaterial>?,
    ): KeysMerge {
        val b = base.orEmpty()
        val localFps = LinkedHashMap<String, String>()
        val localMaterials = LinkedHashMap<String, SyncKeyMaterial>()
        local.forEach { material ->
            localFps[material.key.id] = SyncFileCodec.keyFingerprint(material)
            localMaterials[material.key.id] = material
        }
        val remoteFps = LinkedHashMap<String, String>()
        val remoteMaterials = LinkedHashMap<String, SyncKeyMaterial>()
        remote?.forEach { material ->
            remoteFps[material.key.id] = SyncFileCodec.keyFingerprint(material)
            remoteMaterials[material.key.id] = material
        }
        // An absent remote keys file claims whatever the baseline last exchanged.
        val remoteSide = if (remote == null) b else remoteFps
        val merge = items(
            b, localFps, remoteSide,
            same = { a, c -> a == c },
            keyOf = { "keys:$it" },
        )
        val conflicts = merge.conflicts.values.map { c ->
            val id = c.key.removePrefix("keys:")
            SyncConflict(
                key = c.key,
                section = SyncSection.Keys,
                kindLabel = R.string.sync_section_keys,
                name = (localMaterials[id] ?: remoteMaterials[id])?.key?.name,
                localDeleted = c.local == null,
                remoteDeleted = c.remote == null,
            )
        }
        return KeysMerge(conflicts, merge, localMaterials, remoteMaterials, localFps, remoteFps)
    }

    /** The generic per-item three-way merge described on [SyncMerge]. */
    private fun <T> items(
        base: Map<String, T>,
        local: Map<String, T>,
        remote: Map<String, T>,
        same: (T, T) -> Boolean,
        keyOf: (String) -> String,
    ): SectionMerge<T> {
        val order = ArrayList<String>()
        val values = LinkedHashMap<String, T>()
        val conflicts = LinkedHashMap<String, SectionMerge.Conflict<T>>()
        val ids = LinkedHashSet<String>()
        ids += local.keys
        ids += remote.keys
        for (id in ids) {
            val l = local[id]
            val r = remote[id]
            val bv = base[id]
            val lHas = id in local
            val rHas = id in remote
            val bHas = id in base
            when {
                sameState(lHas, l, rHas, r, same) -> if (lHas) {
                    order += id
                    values[id] = l!!
                }
                sameState(lHas, l, bHas, bv, same) -> if (rHas) {
                    order += id
                    values[id] = r!!
                }
                sameState(rHas, r, bHas, bv, same) -> if (lHas) {
                    order += id
                    values[id] = l!!
                }
                else -> {
                    order += id
                    conflicts[id] = SectionMerge.Conflict(keyOf(id), l, r)
                }
            }
        }
        return SectionMerge(order, values, conflicts)
    }

    /** Two sides hold the same item state: both absent, or both present and equal. */
    private fun <T> sameState(
        aHas: Boolean,
        a: T?,
        bHas: Boolean,
        b: T?,
        same: (T, T) -> Boolean,
    ): Boolean = aHas == bHas && (!aHas || same(a!!, b!!))

    private fun <T> conflict(
        c: SectionMerge.Conflict<T>,
        section: SyncSection,
        kindLabel: Int,
        item: T?,
        name: (T) -> String?,
    ): SyncConflict = SyncConflict(
        key = c.key,
        section = section,
        kindLabel = kindLabel,
        name = item?.let(name),
        localDeleted = c.local == null,
        remoteDeleted = c.remote == null,
    )

    private fun hostItems(json: String?): LinkedHashMap<String, JSONObject> =
        jsonItems(json) { entry ->
            val id = entry.optString("id")
            id.takeIf { it.isNotBlank() }?.let { it to entry }
        }

    private fun profileItems(json: String?): LinkedHashMap<String, JSONObject> =
        jsonItems(json) { entry ->
            val id = entry.optString("id")
            id.takeIf { it.isNotBlank() }?.let { it to entry }
        }

    private fun <T> jsonItems(
        json: String?,
        entry: (JSONObject) -> Pair<String, T>?,
    ): LinkedHashMap<String, T> {
        val out = LinkedHashMap<String, T>()
        val array = json?.let { runCatching { JSONArray(it) }.getOrNull() } ?: return out
        for (index in 0 until array.length()) {
            val obj = array.optJSONObject(index) ?: continue
            val (id, value) = entry(obj) ?: continue
            out[id] = value
        }
        return out
    }

    private fun pluginItems(list: List<SyncPluginEntry>?): LinkedHashMap<String, SyncPluginEntry> {
        val out = LinkedHashMap<String, SyncPluginEntry>()
        list?.forEach { out[it.id] = it }
        return out
    }

    private fun <T : Any> scalarItems(value: T?, key: String): Map<String, T> =
        if (value == null) emptyMap() else mapOf(key to value)

    private fun sameJson(a: JSONObject, b: JSONObject): Boolean =
        SyncFileCodec.canonical(a) == SyncFileCodec.canonical(b)

    private fun itemsJson(items: Map<String, JSONObject>, present: Boolean): String? {
        if (items.isEmpty() && !present) return null
        val array = JSONArray()
        items.values.forEach { array.put(it) }
        return array.toString()
    }

    private fun hostName(json: JSONObject): String? =
        json.optString("name").ifBlank { json.optString("address") }.ifBlank { null }

    private fun profileName(json: JSONObject): String? =
        json.optString("name").ifBlank { json.optString("id") }.ifBlank { null }
}
