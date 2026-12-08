package dev.zerotermux.ssh.data

import dev.zerotermux.ssh.HostKey
import dev.zerotermux.ssh.SshHost
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The host list's storage: concurrent writers must not lose each other's changes, and hosts
 * migrated from the prototype's mock storage must not carry its fabricated host keys.
 */
class SshHostStoreTest {

    private class MemoryStorage : KeyValueStorage {
        private val values = ConcurrentHashMap<String, String>()
        override fun getString(key: String): String? = values[key]
        override fun putString(key: String, value: String) {
            values[key] = value
        }
        override fun remove(key: String) {
            values.remove(key)
        }
    }

    private fun host(id: String) = SshHost(id, id, "$id.example", "user", 22)

    @Test(timeout = 60_000)
    fun `concurrent updates keep every change`() {
        val storage = MemoryStorage()
        val store = SshHostStore(storage, MemoryStorage())
        val writers = 8
        val perWriter = 50
        val start = CountDownLatch(1)
        val threads = (0 until writers).map { writer ->
            thread {
                start.await()
                repeat(perWriter) { index ->
                    // The yield widens the read-modify-write window so a non-atomic update
                    // loses writes reliably instead of passing by timing luck.
                    store.update {
                        Thread.yield()
                        it + host("w$writer-$index")
                    }
                }
            }
        }
        start.countDown()
        threads.forEach { it.join(TimeUnit.SECONDS.toMillis(30)) }
        assertEquals(writers * perWriter, store.hosts.value.size)
        // The persisted JSON is the same list, not a stale intermediate write.
        val persisted = SshHostJson.decode(storage.getString("hosts"))
        assertEquals(store.hosts.value.toSet(), persisted.toSet())
    }

    @Test(timeout = 60_000)
    fun `concurrent updates to the same host keep the last write`() {
        val store = SshHostStore(MemoryStorage(), MemoryStorage())
        store.update { listOf(host("h").copy(lastConnectedAt = 1L)) }
        val start = CountDownLatch(1)
        val threads = (0 until 8).map { writer ->
            thread {
                start.await()
                store.update { list ->
                    Thread.yield()
                    list.map { if (it.id == "h") it.copy(lastConnectedAt = writer * 100L) else it }
                }
            }
        }
        start.countDown()
        threads.forEach { it.join(TimeUnit.SECONDS.toMillis(30)) }
        // Every update was applied to the latest list; the surviving timestamp is one of them.
        val last = store.hosts.value.single().lastConnectedAt
        assertTrue("unexpected lastConnectedAt $last", last != null && last % 100L == 0L && last < 800L)
    }

    @Test
    fun `legacy mock hosts migrate without their fabricated host keys`() {
        val storage = MemoryStorage()
        val legacy = MemoryStorage()
        legacy.putString(
            "hosts",
            SshHostJson.encode(
                listOf(
                    host("real").copy(hostKey = HostKey("ED25519", "SHA256:fake")),
                    host("example-nas").copy(hostKey = HostKey("ED25519", "SHA256:fake")),
                ),
            ),
        )
        val store = SshHostStore(storage, legacy)
        val migrated = store.hosts.value
        assertEquals(listOf("real"), migrated.map { it.id })
        assertNull(migrated.single().hostKey)
        // The migrated list is what later reads and sync exports see.
        assertNull(SshHostJson.decode(storage.getString("hosts")).single().hostKey)
    }

    @Test
    fun `saved hosts load from storage and blank storage migrates once`() {
        val storage = MemoryStorage()
        val legacy = MemoryStorage()
        legacy.putString("hosts", SshHostJson.encode(listOf(host("old"))))
        val first = SshHostStore(storage, legacy)
        assertEquals(listOf("old"), first.hosts.value.map { it.id })
        // Once migrated the file exists, so a second store does not re-run the migration.
        val second = SshHostStore(storage, legacy)
        assertEquals(listOf("old"), second.hosts.value.map { it.id })
        storage.putString("hosts", SshHostJson.encode(listOf(host("new"))))
        assertEquals(listOf("new"), SshHostStore(storage, legacy).hosts.value.map { it.id })
    }
}
