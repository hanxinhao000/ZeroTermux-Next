package dev.zerotermux.environment.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import dev.zerotermux.environment.DirectoryBind
import dev.zerotermux.environment.ROOTFS_RUNTIMES
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.defaultProfileId

/**
 * Runtime profiles, grouped by rootfs runtime. Every runtime always has its default profile;
 * edits to it are saved like any other. Example profiles carry the example- prefix and are never
 * saved.
 */
internal class RuntimeProfileStore(private val preferences: SharedPreferences, showExamples: Boolean) {
    private val state = MutableStateFlow(withDefaults(readSaved()))
    val profiles = state.asStateFlow()

    init {
        setExamples(showExamples)
    }

    fun setExamples(show: Boolean) {
        val own = state.value.filterNot { it.id.startsWith(EXAMPLE_PREFIX) }
        state.value = if (show) own + EXAMPLES else own
    }

    /** Adds a new profile or replaces the one with the same id. */
    fun save(profile: RuntimeProfile) {
        val current = state.value
        state.value = if (current.any { it.id == profile.id }) {
            current.map { if (it.id == profile.id) profile else it }
        } else {
            current + profile
        }
        persist()
    }

    /** Returns a fresh id for a profile that is not saved yet. */
    fun newId(): String = UUID.randomUUID().toString()

    /** Deletes a profile the person made; defaults stay. */
    fun delete(id: String) {
        if (state.value.any { it.id == id && it.builtIn }) return
        state.value = state.value.filterNot { it.id == id }
        persist()
    }

    /** The persisted profiles as the sync file's `runtimeProfiles` array; examples never leave. */
    fun exportJson(): String {
        val data = JSONArray()
        state.value.filterNot { it.id.startsWith(EXAMPLE_PREFIX) }.forEach { data.put(it.toJson()) }
        return data.toString()
    }

    /**
     * Replaces the profiles with the synced [json]; the remote list wins wholesale, unreadable
     * entries are skipped and every runtime's default profile is re-ensured afterwards.
     */
    fun importJson(json: String) {
        val data = runCatching { JSONArray(json) }.getOrNull() ?: return
        // Example profiles are in-memory only; a synced or hand-edited list must not mint them.
        val imported = (0 until data.length()).mapNotNull { data.optJSONObject(it)?.toProfile() }
            .filterNot { it.id.startsWith(EXAMPLE_PREFIX) }
        state.value = withDefaults(imported)
        persist()
    }

    private fun withDefaults(saved: List<RuntimeProfile>): List<RuntimeProfile> =
        ROOTFS_RUNTIMES.map { runtime ->
            saved.firstOrNull { it.id == defaultProfileId(runtime) }
                ?: RuntimeProfile(defaultProfileId(runtime), runtime, name = null)
        } + saved.filterNot { profile -> ROOTFS_RUNTIMES.any { defaultProfileId(it) == profile.id } }

    private fun persist() {
        val data = JSONArray()
        state.value.filterNot { it.id.startsWith(EXAMPLE_PREFIX) }.forEach { data.put(it.toJson()) }
        preferences.edit { putString("profiles", data.toString()) }
    }

    private fun readSaved(): List<RuntimeProfile> {
        val data = runCatching { JSONArray(preferences.getString("profiles", "[]")) }.getOrNull() ?: return emptyList()
        return (0 until data.length()).mapNotNull { index -> data.optJSONObject(index)?.toProfile() }
    }

    companion object {
        const val EXAMPLE_PREFIX = "example-"
        /** The example a sample environment refers to, so editing a shared profile can be tried. */
        const val EXAMPLE_DEVELOPMENT = "${EXAMPLE_PREFIX}development"

        private val EXAMPLES = listOf(
            RuntimeProfile(
                EXAMPLE_DEVELOPMENT, RuntimeKind.PRoot, name = "dev",
                binds = listOf(DirectoryBind("/sdcard/Projects", "/root/projects")),
                dns = listOf("1.1.1.1", "8.8.8.8"),
            ),
            RuntimeProfile(
                "${EXAMPLE_PREFIX}isolated", RuntimeKind.Chroot, name = "server",
                sharedStorage = false, isolate = true, memoryLimitMb = 2048, cpuLimitPercent = 50,
                hostname = "build-box",
            ),
        )
    }
}

/**
 * The process-wide [RuntimeProfileStore]: the view model edits profiles through it and the
 * real environment backend resolves launches through the same instance, so a saved profile is
 * never stale for either side.
 */
internal object RuntimeProfiles {
    @Volatile
    private var instance: RuntimeProfileStore? = null

    fun store(context: Context, showExamples: Boolean): RuntimeProfileStore =
        instance ?: synchronized(this) {
            instance ?: RuntimeProfileStore(
                context.applicationContext.getSharedPreferences("runtime_profiles", Context.MODE_PRIVATE),
                showExamples,
            ).also { instance = it }
        }
}

private fun RuntimeProfile.toJson(): JSONObject = JSONObject()
    .put("id", id)
    .put("runtime", runtime.name)
    .put("name", name ?: JSONObject.NULL)
    .put("sharedStorage", sharedStorage)
    .put("binds", JSONArray(binds.map { JSONObject().put("host", it.host).put("guest", it.guest).put("readOnly", it.readOnly) }))
    .put("dns", JSONArray(dns))
    .put("fakeRoot", fakeRoot)
    .put("isolate", isolate)
    .put("memoryLimitMb", memoryLimitMb ?: JSONObject.NULL)
    .put("cpuLimitPercent", cpuLimitPercent ?: JSONObject.NULL)
    .put("hostname", hostname ?: JSONObject.NULL)
    .put("readOnlyRoot", readOnlyRoot)

private fun JSONObject.toProfile(): RuntimeProfile? {
    val runtime = ROOTFS_RUNTIMES.firstOrNull { it.name == optString("runtime") } ?: return null
    val id = optString("id").takeIf { it.isNotBlank() } ?: return null
    val binds = optJSONArray("binds")
    val dns = optJSONArray("dns")
    return RuntimeProfile(
        id = id,
        runtime = runtime,
        name = optString("name").takeUnless { isNull("name") || it.isBlank() },
        sharedStorage = optBoolean("sharedStorage", true),
        binds = (0 until (binds?.length() ?: 0)).mapNotNull { i ->
            binds?.optJSONObject(i)?.let { DirectoryBind(it.optString("host"), it.optString("guest"), it.optBoolean("readOnly")) }
        },
        dns = (0 until (dns?.length() ?: 0)).mapNotNull { dns?.optString(it)?.takeIf(String::isNotBlank) },
        fakeRoot = optBoolean("fakeRoot", true),
        isolate = optBoolean("isolate"),
        memoryLimitMb = if (isNull("memoryLimitMb")) null else optInt("memoryLimitMb"),
        cpuLimitPercent = if (isNull("cpuLimitPercent")) null else optInt("cpuLimitPercent"),
        hostname = optString("hostname").takeUnless { isNull("hostname") || it.isBlank() },
        readOnlyRoot = optBoolean("readOnlyRoot"),
    )
}
