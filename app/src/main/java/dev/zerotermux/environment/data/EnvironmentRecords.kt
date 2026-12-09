package dev.zerotermux.environment.data

import android.content.SharedPreferences
import androidx.core.content.edit
import dev.zerotermux.common.plainText
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentRecordsFailure
import dev.zerotermux.environment.FIRST_USER_ENVIRONMENT_ID
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.PluginRuntimeRef
import dev.zerotermux.environment.RootfsSource
import dev.zerotermux.environment.RuntimeKind
import org.json.JSONArray
import org.json.JSONObject

/**
 * The on-disk form of a person-created environment, shared by the mock and the real backend so
 * records survive switching the master "mock data" switch. Only fields a record needs are kept:
 * identity, name, runtime choice and the catalog entry an install resumes from.
 */

/** The blank record every backend starts a new environment from. */
internal fun newEnvironmentRecord(id: Long, distribution: Distribution): LinuxEnvironment =
    LinuxEnvironment(
        id = id,
        distribution = distribution,
        runtime = RuntimeKind.PRoot,
        storage = "0 MB",
        status = EnvironmentStatus.Stopped,
    )

/** Only rootfs runtimes are stored; anything else leaves the environment's own runtime in place. */
internal fun savedRuntime(name: String?): RuntimeKind? =
    RuntimeKind.entries.firstOrNull { it.name == name && it.rootfs }

/** What the saved "environments" value decoded to. */
internal sealed interface EnvironmentRecords {
    data class Loaded(val environments: List<LinuxEnvironment>) : EnvironmentRecords

    /**
     * The stored value is not a readable record list. It must be reported, never answered
     * with an empty list: the next save would write "[]" over the user's environments.
     */
    data object Unreadable : EnvironmentRecords
}

/** Reads the saved user environments; an unreadable store reports [EnvironmentRecords.Unreadable]. */
internal fun readEnvironmentRecords(preferences: SharedPreferences): EnvironmentRecords =
    decodeEnvironmentRecords(
        saved = preferences.getString("environments", null),
        created = preferences.getString("created", ""),
    )

/**
 * The pure half of [readEnvironmentRecords]: [saved] is the JSON array, [created] the legacy
 * comma-separated distribution list used before records existed.
 */
internal fun decodeEnvironmentRecords(saved: String?, created: String?): EnvironmentRecords {
    if (saved == null) {
        return EnvironmentRecords.Loaded(
            created.orEmpty().split(",")
                .mapNotNull { value -> Distribution.entries.firstOrNull { it.name == value } }
                .mapIndexed { index, distribution ->
                    newEnvironmentRecord(FIRST_USER_ENVIRONMENT_ID + index, distribution)
                },
        )
    }
    val records = runCatching { JSONArray(saved) }.getOrNull()
        ?: return EnvironmentRecords.Unreadable
    return EnvironmentRecords.Loaded(
        (0 until records.length()).mapNotNull { index ->
            val record = records.optJSONObject(index) ?: return@mapNotNull null
            val id = record.optLong("id")
            val distribution = Distribution.entries.firstOrNull { it.name == record.optString("distribution") }
                ?: return@mapNotNull null
            if (id < FIRST_USER_ENVIRONMENT_ID) return@mapNotNull null
            decodeEnvironmentRecord(record, id, distribution)
        },
    )
}

/** One saved record; null fields fall back to the record defaults [newEnvironmentRecord] sets. */
private fun decodeEnvironmentRecord(
    record: JSONObject,
    id: Long,
    distribution: Distribution,
): LinuxEnvironment {
    val pluginRuntime = readPluginRuntime(record)
    val runtimeName = record.optString("runtime")
    return newEnvironmentRecord(id, distribution).copy(
        customName = record.optString("name").ifBlank { null },
        // A plugin runtime is stored by name; its ref decides availability later.
        runtime = if (pluginRuntime != null || runtimeName == RuntimeKind.Plugin.name) {
            RuntimeKind.Plugin
        } else {
            savedRuntime(runtimeName) ?: RuntimeKind.PRoot
        },
        pluginRuntime = pluginRuntime,
        declaredRuntimes = record.optJSONArray("declaredRuntimes")?.let { list ->
            (0 until list.length()).mapNotNull { savedRuntime(list.optString(it)) }.toSet()
        },
        // An example- profile id is a dead reference once examples are off.
        profileId = record.optString("profileId").takeUnless {
            record.isNull("profileId") || it.isBlank() ||
                it.startsWith(RuntimeProfileStore.EXAMPLE_PREFIX)
        },
        lastUsedAt = if (record.isNull("lastUsedAt")) null else record.optLong("lastUsedAt"),
        rootfs = readRootfs(record),
    )
}

/** The plugin runtime reference a record carries; absent or malformed values read as none. */
private fun readPluginRuntime(record: JSONObject): PluginRuntimeRef? {
    val value = record.optJSONObject("pluginRuntime") ?: return null
    val plugin = value.optString("plugin")
    val runtime = value.optString("runtime")
    if (plugin.isBlank() || runtime.isBlank()) return null
    return PluginRuntimeRef(pluginId = plugin, runtimeId = runtime)
}

/**
 * Writes every user-created environment back; [nextId] is the id the next creation takes.
 * [failure] freezes the write: while the stored records are unreadable, saving the in-memory
 * list would overwrite the user's data with whatever happens to be loaded — nothing.
 */
internal fun persistEnvironmentRecords(
    preferences: SharedPreferences,
    environments: List<LinuxEnvironment>,
    nextId: Long,
    failure: EnvironmentRecordsFailure?,
) {
    if (failure != null) return
    preferences.edit {
        putString("environments", encodeEnvironmentRecords(environments))
        putLong("next_environment_id", nextId)
        remove("created")
    }
}

/** The pure half of [persistEnvironmentRecords]: the JSON array of user-created records. */
internal fun encodeEnvironmentRecords(environments: List<LinuxEnvironment>): String {
    val records = JSONArray()
    environments.filter { it.isUserCreated }.forEach { env ->
        records.put(
            JSONObject()
                .put("id", env.id)
                .put("distribution", env.distribution.name)
                .put("name", env.customName.orEmpty())
                .put("runtime", env.runtime.name)
                .put("declaredRuntimes", env.declaredRuntimes?.let { set -> JSONArray(set.map { it.name }) })
                .put("profileId", env.profileId ?: JSONObject.NULL)
                .put("lastUsedAt", env.lastUsedAt ?: JSONObject.NULL)
                .put("rootfs", env.rootfs?.let(::rootfsJson) ?: JSONObject.NULL)
                .put(
                    "pluginRuntime",
                    env.pluginRuntime?.let {
                        JSONObject().put("plugin", it.pluginId).put("runtime", it.runtimeId)
                    } ?: JSONObject.NULL,
                ),
        )
    }
    return records.toString()
}

/** The catalog entry an environment downloads; records without a valid one keep none. */
private fun readRootfs(record: JSONObject): RootfsSource? {
    val value = record.optJSONObject("rootfs") ?: return null
    val url = value.optString("url")
    val sha256 = value.optString("sha256")
    // A file:// source is already on the device, so imports store no catalog hash for it;
    // every fetched source still needs one or the download cannot be verified.
    if (url.isBlank() || (sha256.isBlank() && !url.startsWith(LOCAL_FILE_PREFIX))) return null
    val chunks = value.optJSONArray("chunkSha256")
    return RootfsSource(
        itemId = value.optString("itemId"),
        url = url,
        sha256 = sha256,
        size = value.optLong("size"),
        chunkSize = if (value.isNull("chunkSize")) null else value.optLong("chunkSize"),
        chunkSha256 = chunks?.let { list -> (0 until list.length()).map { list.optString(it) } }
            ?: emptyList(),
        format = value.optString("format"),
        compression = value.optString("compression"),
        distribution = value.optString("distribution"),
        release = value.optString("release"),
        installedSize = value.optLong("installedSize"),
        entryPrefix = value.optString("entryPrefix").ifEmpty { null },
    )
}

private fun rootfsJson(source: RootfsSource): JSONObject = JSONObject()
    .put("itemId", source.itemId)
    .put("url", source.url)
    .put("sha256", source.sha256)
    .put("size", source.size)
    .put("chunkSize", source.chunkSize ?: JSONObject.NULL)
    .put("chunkSha256", JSONArray(source.chunkSha256))
    .put("format", source.format)
    .put("compression", source.compression)
    .put("distribution", source.distribution)
    .put("release", source.release)
    .put("installedSize", source.installedSize)
    .put("entryPrefix", source.entryPrefix ?: JSONObject.NULL)

/** Trims a name the way every backend accepts it; blank means "no custom name". */
internal fun normalizedName(name: String): String? = name.plainText().trim().ifBlank { null }
