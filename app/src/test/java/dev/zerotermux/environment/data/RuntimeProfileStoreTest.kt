package dev.zerotermux.environment.data

import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Example profiles are in-memory only: they never reach the saved list or an import. */
class RuntimeProfileStoreTest {

    private fun profileJson(id: String) =
        """{"id":"$id","runtime":"PRoot","name":null,"sharedStorage":true,""" +
            """"binds":[],"dns":[],"fakeRoot":true,"isolate":false,""" +
            """"memoryLimitMb":null,"cpuLimitPercent":null,"hostname":null,"readOnlyRoot":false}"""

    private fun store(saved: String = "[]") =
        RuntimeProfileStore(FakePreferences(mapOf("profiles" to saved)), showExamples = false)

    @Test
    fun `import skips example profiles`() {
        val store = store()
        store.importJson("[${profileJson("example-dev")},${profileJson("real-1")}]")
        val ids = store.profiles.value.map { it.id }
        assertTrue(ids.contains("real-1"))
        assertFalse(ids.any { it.startsWith(RuntimeProfileStore.EXAMPLE_PREFIX) })
        // Only the per-runtime defaults plus the one imported profile survive.
        assertEquals(4, ids.size)
    }

    @Test
    fun `example profiles shown in memory are never persisted`() {
        val prefs = FakePreferences(mutableMapOf<String, Any>("profiles" to "[]"))
        val store = RuntimeProfileStore(prefs, showExamples = false)
        store.setExamples(true)
        store.setExamples(false)
        store.save(RuntimeProfile("mine", RuntimeKind.PRoot, name = "x"))
        val saved = prefs.getString("profiles", "") ?: ""
        assertFalse(saved.contains(RuntimeProfileStore.EXAMPLE_PREFIX))
        assertTrue(saved.contains("mine"))
    }
}
