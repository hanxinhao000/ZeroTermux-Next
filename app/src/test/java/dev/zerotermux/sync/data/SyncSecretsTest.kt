package dev.zerotermux.sync.data

import dev.zerotermux.ssh.data.PrivateKeySealer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Sync secrets tell "not stored" apart from "stored but unreadable": [AndroidSyncSecrets.read]
 * returns null only for the former and throws [SyncSecretUnreadable] for the latter, and the
 * present/unreadable flows keep the settings page honest about which is which.
 */
class SyncSecretsTest {

    private class MemoryStorage : SyncSecretStorage {
        val values = mutableMapOf<String, String>()
        override fun all(): Map<String, String> = values.toMap()
        override fun get(key: String): String? = values[key]
        override fun put(key: String, value: String) {
            values[key] = value
        }
        override fun remove(key: String) {
            values.remove(key)
        }
    }

    /** Reverses the bytes like the Keystore sealer's stand-in; [broken] makes every open fail. */
    private class ReversingSealer(private val broken: Boolean = false) : PrivateKeySealer {
        override fun seal(plain: ByteArray): ByteArray = plain.reversedArray()
        override fun open(sealed: ByteArray): ByteArray {
            if (broken) throw IllegalStateException("the keystore is unavailable")
            return sealed.reversedArray()
        }
    }

    private fun secrets(
        storage: MemoryStorage = MemoryStorage(),
        sealer: PrivateKeySealer = ReversingSealer(),
    ) = AndroidSyncSecrets(storage, sealer)

    @Test
    fun `read returns null when nothing is stored`() {
        val secrets = secrets()
        assertNull(secrets.read(SyncSecrets.WORKERS_TOKEN))
        assertFalse(secrets.has(SyncSecrets.WORKERS_TOKEN))
        assertTrue(secrets.present.value.isEmpty())
        assertTrue(secrets.unreadable.value.isEmpty())
    }

    @Test
    fun `write then read round-trips and reports present`() {
        val secrets = secrets()
        secrets.write(SyncSecrets.WORKERS_TOKEN, "tok-123")
        secrets.write(SyncSecrets.WEB_DAV_PASSWORD, "pw")
        assertEquals("tok-123", secrets.read(SyncSecrets.WORKERS_TOKEN))
        assertEquals("pw", secrets.read(SyncSecrets.WEB_DAV_PASSWORD))
        assertTrue(secrets.has(SyncSecrets.WORKERS_TOKEN))
        assertEquals(
            setOf(SyncSecrets.WORKERS_TOKEN, SyncSecrets.WEB_DAV_PASSWORD),
            secrets.present.value,
        )
        assertTrue(secrets.unreadable.value.isEmpty())
    }

    @Test
    fun `write null removes the secret`() {
        val secrets = secrets()
        secrets.write(SyncSecrets.WEB_DAV_PASSWORD, "pw")
        secrets.write(SyncSecrets.WEB_DAV_PASSWORD, null)
        assertNull(secrets.read(SyncSecrets.WEB_DAV_PASSWORD))
        assertTrue(secrets.present.value.isEmpty())
    }

    @Test
    fun `a stored value that is not sealed data is unreadable, not absent`() {
        val storage = MemoryStorage()
        val secrets = secrets(storage)
        secrets.write(SyncSecrets.WORKERS_TOKEN, "tok-123")
        // A lost Keystore key or a damaged blob leaves bytes the sealer cannot open.
        storage.values["secret_${SyncSecrets.WORKERS_TOKEN}"] = "!!!not-sealed-data!!!"
        assertThrows(SyncSecretUnreadable::class.java) {
            secrets.read(SyncSecrets.WORKERS_TOKEN)
        }
        // The flows notice on the next write.
        secrets.write(SyncSecrets.WEB_DAV_PASSWORD, "pw")
        assertFalse(SyncSecrets.WORKERS_TOKEN in secrets.present.value)
        assertTrue(SyncSecrets.WORKERS_TOKEN in secrets.unreadable.value)
        assertEquals(setOf(SyncSecrets.WEB_DAV_PASSWORD), secrets.present.value)
    }

    @Test
    fun `a sealer that cannot open marks the secret unreadable`() {
        val secrets = secrets(sealer = ReversingSealer(broken = true))
        secrets.write(SyncSecrets.WORKERS_TOKEN, "tok-123")
        assertTrue(SyncSecrets.WORKERS_TOKEN in secrets.unreadable.value)
        assertFalse(SyncSecrets.WORKERS_TOKEN in secrets.present.value)
        assertThrows(SyncSecretUnreadable::class.java) {
            secrets.read(SyncSecrets.WORKERS_TOKEN)
        }
    }

    @Test
    fun `writing again repairs an unreadable secret`() {
        val storage = MemoryStorage()
        val secrets = secrets(storage)
        secrets.write(SyncSecrets.WORKERS_TOKEN, "old")
        storage.values["secret_${SyncSecrets.WORKERS_TOKEN}"] = "junk"
        secrets.write(SyncSecrets.WORKERS_TOKEN, "new")
        assertEquals("new", secrets.read(SyncSecrets.WORKERS_TOKEN))
        assertTrue(SyncSecrets.WORKERS_TOKEN in secrets.present.value)
        assertTrue(secrets.unreadable.value.isEmpty())
    }
}
