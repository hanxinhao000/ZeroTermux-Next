package io.zerotermux.next.ai.data

import io.zerotermux.next.ssh.data.KeyValueStorage
import io.zerotermux.next.ssh.data.PrivateKeySealer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AiKeyStoreTest {

    private class MemoryStorage : KeyValueStorage {
        val values = mutableMapOf<String, String>()
        override fun getString(key: String): String? = values[key]
        override fun putString(key: String, value: String) {
            values[key] = value
        }
        override fun remove(key: String) {
            values.remove(key)
        }
    }

    /** A stand-in for the Keystore sealer: reverses the bytes so a stored value is visibly not the key. */
    private class ReversingSealer : PrivateKeySealer {
        override fun seal(plain: ByteArray): ByteArray = plain.reversedArray()
        override fun open(sealed: ByteArray): ByteArray = sealed.reversedArray()
    }

    @Test
    fun savedKeyRoundTripsAndIsNotStoredInPlaintext() {
        val storage = MemoryStorage()
        val keys = AiKeyStore(storage, ReversingSealer())
        assertFalse(keys.hasKey())
        assertNull(keys.apiKey())

        keys.save("sk-secret-123")
        assertTrue(keys.hasKey())
        assertEquals("sk-secret-123", keys.apiKey())
        assertTrue(storage.values.values.none { it.contains("sk-secret-123") })
    }

    @Test
    fun clearRemovesTheKey() {
        val keys = AiKeyStore(MemoryStorage(), ReversingSealer())
        keys.save("sk-x")
        keys.clear()
        assertFalse(keys.hasKey())
        assertNull(keys.apiKey())
    }

    @Test
    fun unreadableStoredValueReadsAsNoKey() {
        val storage = MemoryStorage()
        val keys = AiKeyStore(storage, ReversingSealer())
        keys.save("sk-x")
        // A value the sealer cannot open — e.g. written before the Keystore key was lost.
        val entry = storage.values.entries.first()
        storage.values.clear()
        storage.values[entry.key] = "not-base64!!!"
        assertFalse(keys.hasKey())
        assertNull(keys.apiKey())
    }
}
