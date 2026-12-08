package dev.zerotermux.environment.data

import android.content.SharedPreferences
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentRecordsFailure
import dev.zerotermux.environment.FIRST_USER_ENVIRONMENT_ID
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RootfsSource
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EnvironmentRecordsTest {

    /** The readable half of [decodeEnvironmentRecords]; unreadable input fails the cast loudly. */
    private fun decode(saved: String?, created: String = ""): List<LinuxEnvironment> =
        (decodeEnvironmentRecords(saved, created) as EnvironmentRecords.Loaded).environments

    @Test
    fun `legacy created list becomes user records`() {
        val envs = decode(saved = null, created = "Debian,Ubuntu")
        assertEquals(2, envs.size)
        assertEquals(FIRST_USER_ENVIRONMENT_ID, envs[0].id)
        assertEquals(Distribution.Debian, envs[0].distribution)
        assertEquals(Distribution.Ubuntu, envs[1].distribution)
        assertTrue(envs.all { it.runtime == RuntimeKind.PRoot && it.status.name == "Stopped" })
    }

    @Test
    fun `records round trip keeps identity name runtime profile and rootfs`() {
        val source = RootfsSource(
            itemId = "debian-13",
            url = "debian/dists/trixie/main/binary/arm64/",
            sha256 = "ab12",
            size = 100,
            chunkSize = 50,
            chunkSha256 = listOf("cd34"),
            format = "tar.zst",
            compression = "zstd",
            distribution = "debian",
            release = "trixie",
            installedSize = 300,
        )
        val env = LinuxEnvironment(
            id = 7,
            distribution = Distribution.Alpine,
            runtime = RuntimeKind.ChrootNg,
            storage = "1 GB",
            status = dev.zerotermux.environment.EnvironmentStatus.Stopped,
            customName = "build box",
            declaredRuntimes = setOf(RuntimeKind.PRoot, RuntimeKind.ChrootNg),
            profileId = "default-ChrootNg",
            rootfs = source,
        )
        val decoded = decode(encodeEnvironmentRecords(listOf(env)))
        assertEquals(1, decoded.size)
        val back = decoded.single()
        assertEquals(7L, back.id)
        assertEquals(Distribution.Alpine, back.distribution)
        assertEquals("build box", back.customName)
        assertEquals(RuntimeKind.ChrootNg, back.runtime)
        assertEquals(setOf(RuntimeKind.PRoot, RuntimeKind.ChrootNg), back.declaredRuntimes)
        assertEquals("default-ChrootNg", back.profileId)
        assertEquals(source, back.rootfs)
    }

    @Test
    fun `builtin ids and non rootfs runtimes never persist`() {
        val termux = LinuxEnvironment(
            id = 3, distribution = Distribution.Termux, runtime = RuntimeKind.Termux,
            storage = "0 MB", status = dev.zerotermux.environment.EnvironmentStatus.Ready,
        )
        val user = newEnvironmentRecord(4, Distribution.Debian).copy(runtime = RuntimeKind.Avf)
        val json = encodeEnvironmentRecords(listOf(termux, user))
        val array = JSONArray(json)
        assertEquals(1, array.length())
        assertEquals(4, array.getJSONObject(0).getLong("id"))
        // Avf is not a rootfs runtime, so the record falls back to PRoot on decode.
        assertEquals(RuntimeKind.PRoot, decode(json).single().runtime)
    }

    @Test
    fun `broken records are skipped not fatal`() {
        val json = """[{"id":4,"distribution":"Debian"},{"id":2,"distribution":"Ubuntu"},"junk",{"id":9}]"""
        val envs = decode(json)
        assertEquals(1, envs.size)
        assertEquals(4L, envs.single().id)
        assertNull(envs.single().rootfs)
    }

    @Test
    fun `unparseable saved value is unreadable not an empty list`() {
        // The old code returned emptyList() here, so the next save wrote "[]" over the data.
        assertEquals(EnvironmentRecords.Unreadable, decodeEnvironmentRecords("not json", ""))
        assertEquals(EnvironmentRecords.Unreadable, decodeEnvironmentRecords("{\"a\":1}", ""))
        // An empty array is a readable "no environments", not a failure.
        assertEquals(
            emptyList<LinuxEnvironment>(),
            (decodeEnvironmentRecords("[]", "") as EnvironmentRecords.Loaded).environments,
        )
    }

    @Test
    fun `unreadable records refuse to be overwritten`() {
        val prefs = FakePreferences(mapOf("environments" to "corrupt{"))
        persistEnvironmentRecords(
            prefs, emptyList(), FIRST_USER_ENVIRONMENT_ID, EnvironmentRecordsFailure.Unreadable,
        )
        assertEquals("corrupt{", prefs.getString("environments", null))
        // Without the failure the same call writes normally.
        persistEnvironmentRecords(prefs, emptyList(), FIRST_USER_ENVIRONMENT_ID, null)
        assertEquals("[]", prefs.getString("environments", null))
    }

    /** In-memory [SharedPreferences] for the record-persistence tests. */
    private class FakePreferences(initial: Map<String, Any>) : SharedPreferences {
        private val values = initial.toMutableMap()

        override fun getAll(): MutableMap<String, *> = values
        override fun getString(key: String, defValue: String?): String? =
            values[key] as? String ?: defValue
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = key in values
        override fun edit(): SharedPreferences.Editor = Editor()
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener,
        ) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener,
        ) = Unit

        private inner class Editor : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private var clearAll = false

            override fun putString(key: String, value: String?): SharedPreferences.Editor =
                apply { pending[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor =
                apply { pending[key] = values }
            override fun putInt(key: String, value: Int): SharedPreferences.Editor =
                apply { pending[key] = value }
            override fun putLong(key: String, value: Long): SharedPreferences.Editor =
                apply { pending[key] = value }
            override fun putFloat(key: String, value: Float): SharedPreferences.Editor =
                apply { pending[key] = value }
            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor =
                apply { pending[key] = value }
            override fun remove(key: String): SharedPreferences.Editor = apply { pending[key] = null }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clearAll) values.clear()
                pending.forEach { (key, value) ->
                    if (value == null) values.remove(key) else values[key] = value
                }
            }
        }
    }
}
