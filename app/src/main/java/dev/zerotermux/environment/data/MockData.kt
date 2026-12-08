package dev.zerotermux.environment.data

import android.content.Context
import android.content.SharedPreferences
import dev.zerotermux.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Boolean key-value storage the master switch persists through, so JVM tests can fake it. */
internal interface FlagStore {
    fun get(key: String): Boolean
    fun put(key: String, value: Boolean)
}

internal class PreferenceFlags(private val preferences: SharedPreferences) : FlagStore {
    override fun get(key: String): Boolean = preferences.getBoolean(key, false)
    override fun put(key: String, value: Boolean) {
        preferences.edit().putBoolean(key, value).apply()
    }
}

/**
 * The one "mock data" switch of the debug tools: example environments, sessions, SSH hosts,
 * keys, plugins and runtime profiles, plus every fault switch, exist only while it is on.
 * Off — the default and the only state a release build can be in — every page lists and runs
 * real data only. The choice persists across launches; [allowed] is the build's SAMPLE_TOOLS
 * flag, so a release ignores a stored "on" rather than ever showing mock data.
 */
internal class MockDataSettings(
    private val store: FlagStore,
    private val allowed: Boolean,
) {
    private val state = MutableStateFlow(allowed && store.get(KEY))
    val enabled: StateFlow<Boolean> = state.asStateFlow()

    fun setEnabled(show: Boolean) {
        if (!allowed) return
        store.put(KEY, show)
        state.value = show
    }

    private companion object {
        const val KEY = "mock_data"
    }
}

/** The process-wide [MockDataSettings] the environment backend's facade and the debug page share. */
internal object MockData {
    @Volatile
    private var instance: MockDataSettings? = null

    fun settings(context: Context): MockDataSettings = instance ?: synchronized(this) {
        instance ?: MockDataSettings(
            PreferenceFlags(context.applicationContext.getSharedPreferences("mock_data", Context.MODE_PRIVATE)),
            allowed = BuildConfig.SAMPLE_TOOLS,
        ).also { instance = it }
    }
}
